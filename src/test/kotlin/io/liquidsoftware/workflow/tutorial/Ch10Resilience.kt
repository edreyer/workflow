@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.tutorial.ch10

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import arrow.resilience.Schedule
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.pipeline.Workflow
import io.liquidsoftware.workflow.pipeline.recover
import io.liquidsoftware.workflow.pipeline.retry
import io.liquidsoftware.workflow.pipeline.timeout
import io.liquidsoftware.workflow.pipeline.useCase
import io.liquidsoftware.workflow.pipeline.workflow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

// Tutorial chapter 10: docs/tutorial/10-resilience.md

data class Order(val id: String, val total: Long)
data class PaidOrder(val order: Order, val payment: Payment)

sealed interface Payment {
  data class Charged(val chargeId: String) : Payment
  data object PendingReview : Payment
}

sealed interface PaymentError {
  data object Declined : PaymentError
  data object Unavailable : PaymentError
  data object NeedsReconciliation : PaymentError
}

/** A gateway that answers each call with the next scripted response. */
class PaymentGateway(private vararg val responses: Response) {
  sealed interface Response
  data object Ok : Response
  data object Decline : Response
  data object Busy : Response // explicitly refused before any debit
  data object Crash : Response // simulate a client bug
  data class Slow(val by: Duration) : Response

  var debits = 0
    private set
  var calls = 0
    private set

  context(_: Raise<PaymentError>)
  suspend fun charge(order: Order): String {
    val response = responses.getOrElse(calls++) { Ok }
    when (response) {
      Ok, is Slow -> debits++
      Decline -> raise(PaymentError.Declined)
      Busy -> raise(PaymentError.Unavailable)
      Crash -> error("client defect")
    }
    if (response is Slow) delay(response.by) // the charge already happened
    return "ch-${order.id}-$calls"
  }
}

// No provider deduplication. Only retry a known refusal before the debit.
val transient: Schedule<Failure<PaymentError>, *> =
  Schedule.exponential<Failure<PaymentError>>(200.milliseconds)
    .and(Schedule.recurs(2))
    .doWhile { failure, _ -> failure == Failure.Raised(PaymentError.Unavailable) }

fun chargeCard(gateway: PaymentGateway): Workflow<Order, PaidOrder, PaymentError> =
  workflow<Order, PaidOrder, PaymentError>("charge-card") { order ->
    PaidOrder(order, Payment.Charged(gateway.charge(order)))
  }
    .timeout(2.seconds) { PaymentError.NeedsReconciliation }
    .retry(transient)
    // Large declined orders go to manual review instead of failing. Other errors stay errors.
    .recover { order, error ->
      if (error == PaymentError.Declined && order.total >= 10_000) PaidOrder(order, Payment.PendingReview) else raise(error)
    }

fun placeOrder(gateway: PaymentGateway): UseCase<Order, Failure<PaymentError>, Payment> =
  useCase("PlaceOrder") {
    startWith { order -> order }
      .then(chargeCard(gateway))
      .result { paid -> paid.payment }
  }

class Ch10ResilienceTest {
  private val order = Order("o-1", 2_500)

  @Test
  fun `transient failures are retried`() = runTest {
    val gateway = PaymentGateway(PaymentGateway.Busy, PaymentGateway.Busy)

    assertEquals(Either.Right(Payment.Charged("ch-o-1-3")), placeOrder(gateway)(order))
    assertEquals(3, gateway.calls)
  }

  @Test
  fun `a missing reply needs reconciliation before another charge`() = runTest {
    val gateway = PaymentGateway(PaymentGateway.Slow(5.seconds))

    val result = placeOrder(gateway)(order)
    assertEquals(1, gateway.debits)
    assertEquals(1, gateway.calls)
    assertEquals(Either.Left(Failure.Raised(PaymentError.NeedsReconciliation)), result)
  }

  @Test
  fun `an unexpected client defect is never retried`() = runTest {
    val gateway = PaymentGateway(PaymentGateway.Crash)

    assertIs<Failure.Unexpected>(placeOrder(gateway)(order).leftOrNull())
    assertEquals(1, gateway.calls)
  }

  @Test
  fun `the step fails with the last failure when the schedule stops`() = runTest {
    val gateway = PaymentGateway(PaymentGateway.Busy, PaymentGateway.Busy, PaymentGateway.Busy)

    assertEquals(Either.Left(Failure.Raised(PaymentError.Unavailable)), placeOrder(gateway)(order))
    assertEquals(3, gateway.calls)
  }

  @Test
  fun `a decline is not retried, and recover decides what it means`() = runTest {
    assertEquals(Either.Left(Failure.Raised(PaymentError.Declined)), placeOrder(PaymentGateway(PaymentGateway.Decline))(order))
    assertEquals(
      Either.Right(Payment.PendingReview),
      placeOrder(PaymentGateway(PaymentGateway.Decline))(Order("o-2", 50_000)),
    )
  }
}

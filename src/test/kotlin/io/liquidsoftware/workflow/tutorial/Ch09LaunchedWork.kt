@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.tutorial.ch09

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.pipeline.LaunchedFailureEvent
import io.liquidsoftware.workflow.pipeline.UseCaseConfig
import io.liquidsoftware.workflow.pipeline.UseCaseSummary
import io.liquidsoftware.workflow.pipeline.Workflow
import io.liquidsoftware.workflow.pipeline.useCase
import io.liquidsoftware.workflow.pipeline.useCaseConfig
import io.liquidsoftware.workflow.pipeline.workflow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

// Tutorial chapter 9: docs/tutorial/09-launched-work.md

data class Order(val id: String, val email: String)
data class DeliveryEstimate(val orderId: String, val days: Int)
data class OrderConfirmation(val orderId: String, val deliveryDays: Int, val emailed: Boolean)

data class ConfirmationEmailed(val orderId: String) : Event
data class AuditRecorded(val orderId: String) : Event

sealed interface OrderError {
  data object SaveRejected : OrderError
  data object MailUnavailable : OrderError
}

class Orders(private val reject: Boolean = false) {
  context(_: Raise<OrderError>)
  suspend fun save(order: Order): Order {
    delay(200)
    ensure(!reject) { OrderError.SaveRejected }
    return order
  }
}

class Mailer(private val latencySeconds: Int = 1, private val down: Boolean = false) {
  val sent = mutableListOf<String>()

  context(_: Raise<OrderError>)
  suspend fun send(to: String) {
    delay(latencySeconds.seconds)
    ensure(!down) { OrderError.MailUnavailable }
    sent += to
  }
}

fun sendConfirmation(mailer: Mailer): Workflow<Order, Unit, OrderError> =
  workflow("send-confirmation") { order ->
    mailer.send(order.email)
    emit(ConfirmationEmailed(order.id))
  }

val recordAudit: Workflow<Order, Unit, Nothing> =
  workflow("record-audit") { order -> delay(3.seconds); emit(AuditRecorded(order.id)) }

fun placeOrder(
  mailer: Mailer,
  config: UseCaseConfig = UseCaseConfig.Default,
  orders: Orders = Orders(),
): UseCase<Order, Failure<OrderError>, OrderConfirmation> =
  useCase("PlaceOrder", config = config) {
    startWith { order -> order }
      .then("save-order") { order -> orders.save(order) }
      .thenLaunch(sendConfirmation(mailer), timeout = 2.seconds)
      .then("estimate-delivery") { order ->
        delay(200)
        DeliveryEstimate(order.id, days = 3)
      }
      .result { estimate ->
        OrderConfirmation(estimate.orderId, estimate.days, emailed = events.any { it is ConfirmationEmailed })
      }
  }

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class Ch09LaunchedWorkTest {
  private val order = Order("o-1", "person@example.com")

  @Test
  fun `a rejected save never sends a confirmation`() = runTest {
    val mailer = Mailer()
    val result = placeOrder(mailer, orders = Orders(reject = true))(order)

    assertEquals(Either.Left(Failure.Raised(OrderError.SaveRejected)), result)
    assertEquals(emptyList(), mailer.sent)
    assertEquals(200, currentTime)
  }

  @Test
  fun `launched work runs alongside later steps`() = runTest {
    assertEquals(Either.Right(OrderConfirmation("o-1", 3, emailed = true)), placeOrder(Mailer())(order))
    assertEquals(1_200, currentTime) // save first, then overlap the send with independent work
  }

  @Test
  fun `a launched failure never fails the use case`() = runTest {
    val summaries = mutableListOf<UseCaseSummary>()
    val config = useCaseConfig { onSummary { summaries += it } }

    assertEquals(Either.Right(OrderConfirmation("o-1", 3, emailed = false)), placeOrder(Mailer(down = true), config)(order))
    assertEquals(listOf("thenLaunch failure send-confirmation (MailUnavailable)"), summaries.single().launchedFailures)
  }

  @Test
  fun `a launched timeout is reported as a launched failure`() = runTest {
    val result = useCase<Order, OrderError, List<Event>>("PlaceOrder") {
      startWith { order -> order }
        .thenLaunch(sendConfirmation(Mailer(latencySeconds = 5)), timeout = 2.seconds)
        .result { events }
    }(order)

    assertEquals(
      Either.Right(listOf<Event>(LaunchedFailureEvent("send-confirmation", "thenLaunch timeout: send-confirmation"))),
      result,
    )
  }

  @Test
  fun `launchTimeout sets the default for work that passes no timeout`() = runTest {
    val config = useCaseConfig { launchTimeout(1.seconds) }
    val audited = useCase<Order, Nothing, Int>("PlaceOrder", config = config) {
      startWith { order -> order }
        .thenLaunch(recordAudit)
        .result { events.filterIsInstance<LaunchedFailureEvent>().size }
    }

    assertEquals(Either.Right(1), audited(order))
    assertEquals(1_000, currentTime)
  }
}

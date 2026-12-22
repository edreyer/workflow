@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.pipeline

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.ensureNotNull
import arrow.core.raise.context.raise
import arrow.core.raise.context.withError
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.Outcome
import io.liquidsoftware.workflow.UseCase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import io.liquidsoftware.workflow.useCase as newUseCase
import io.liquidsoftware.workflow.useCaseConfig as newUseCaseConfig

/** The before and after of docs/migrations/0.14.0.md, which give callers the same results. */
class MigrationTest {
  data class PlaceOrder(val orderId: String, val customerId: String, val items: List<String>, val cardToken: String)
  data class Customer(val email: String, val member: Boolean)
  data class OrderDto(val orderId: String, val total: Long, val chargeId: String)

  sealed interface OrderError {
    data object EmptyOrder : OrderError
    data object UnknownCustomer : OrderError
    data class PaymentFailed(val error: PaymentError) : OrderError
  }

  enum class PaymentError { Declined, TimedOut }

  private object Customers {
    context(_: Raise<OrderError>)
    fun find(id: String): Customer = ensureNotNull(known[id]) { OrderError.UnknownCustomer }
    private val known = mapOf("alice" to Customer("alice@example.com", true), "bob" to Customer("bob@example.com", false))
  }

  private object Catalog {
    fun price(items: List<String>): Long = items.size * 1_000L
  }

  private object Payments {
    context(_: Raise<PaymentError>)
    suspend fun charge(cardToken: String, total: Long): String {
      ensure(cardToken != "declined") { PaymentError.Declined }
      if (cardToken == "slow") awaitCancellation()
      check(cardToken != "broken") { "gateway is down" }
      return "ch-$total"
    }
  }

  private class Mailer {
    val sent = mutableListOf<String>()
    fun send(to: String, chargeId: String) { sent += "$to $chargeId" }
  }

  private fun before(mailer: Mailer, config: UseCaseConfig): UseCase<PlaceOrder, Failure<OrderError>, OrderDto> {
    data class PricedOrder(val command: PlaceOrder, val customer: Customer, val total: Long)
    data class PaidOrder(val priced: PricedOrder, val chargeId: String)

    val loadCustomer = workflow<PlaceOrder, Customer, OrderError>("load-customer") { Customers.find(it.customerId) }
    val priceItems = workflow<PlaceOrder, Long, OrderError>("price-items") { Catalog.price(it.items) }
    val memberDiscount = workflow<PricedOrder, PricedOrder, OrderError>("member-discount") { it.copy(total = it.total - it.total / 10) }
    val chargeCard = workflow<PricedOrder, PaidOrder, PaymentError>("charge-card") {
      PaidOrder(it, Payments.charge(it.command.cardToken, it.total))
    }
      .timeout(2.seconds) { PaymentError.TimedOut }
      .mapError { OrderError.PaymentFailed(it) }
    val sendReceipt = workflow<PaidOrder, Unit, OrderError>("send-receipt") { mailer.send(it.priced.customer.email, it.chargeId) }

    return useCase("PlaceOrder", config = config) {
      startWith { command ->
        ensure(command.items.isNotEmpty()) { OrderError.EmptyOrder }
        command
      }
        .parallelJoin(loadCustomer, priceItems) { customer, total -> PricedOrder(this, customer, total) }
        .thenIf(memberDiscount) { it.customer.member }
        .then(chargeCard)
        .thenLaunch(sendReceipt, timeout = 5.seconds)
        .result { paid -> OrderDto(paid.priced.command.orderId, paid.priced.total, paid.chargeId) }
    }
  }

  private fun after(mailer: Mailer, config: io.liquidsoftware.workflow.UseCaseConfig) =
    newUseCase("PlaceOrder", config = config) { command: PlaceOrder ->
      ensure(command.items.isNotEmpty()) { OrderError.EmptyOrder }
      val (customer, price) = parallel(
        { step("load-customer") { Customers.find(command.customerId) } },
        { step("price-items") { Catalog.price(command.items) } },
      )
      val total = if (customer.member) step("member-discount") { price - price / 10 } else price
      val chargeId = step("charge-card") {
        withError({ OrderError.PaymentFailed(it) }) {
          withTimeoutOrNull(2.seconds) { Payments.charge(command.cardToken, total) } ?: raise(PaymentError.TimedOut)
        }
      }
      launch("send-receipt", timeout = 5.seconds) { mailer.send(customer.email, chargeId) }
      OrderDto(command.orderId, total, chargeId)
    }

  @Test
  fun `the converted use case gives callers the same results`() = runTest {
    val order = PlaceOrder("o-1", "alice", listOf("book", "pen"), "tok")
    val expected = mapOf(
      order to Either.Right(OrderDto("o-1", 1_800, "ch-1800")),
      order.copy(customerId = "bob") to Either.Right(OrderDto("o-1", 2_000, "ch-2000")),
      order.copy(items = emptyList()) to Either.Left(Failure.Raised(OrderError.EmptyOrder)),
      order.copy(customerId = "eve") to Either.Left(Failure.Raised(OrderError.UnknownCustomer)),
      order.copy(cardToken = "declined") to Either.Left(Failure.Raised(OrderError.PaymentFailed(PaymentError.Declined))),
      order.copy(cardToken = "slow") to Either.Left(Failure.Raised(OrderError.PaymentFailed(PaymentError.TimedOut))),
      order.copy(cardToken = "broken") to Either.Left("IllegalStateException"),
    )

    for ((command, result) in expected) {
      val sentBefore = Mailer()
      val sentAfter = Mailer()
      val ranBefore = mutableListOf<Pair<String, Boolean>>()
      val ranAfter = mutableListOf<Pair<String, Boolean>>()
      val old = before(sentBefore, useCaseConfig { onSummary { s -> ranBefore += s.executions.map { it.workflowId to it.succeeded } } })
      val new = after(sentAfter, newUseCaseConfig { onSummary { s -> ranAfter += s.steps.map { it.name to (it.outcome == Outcome.Succeeded) } } })

      for (run in listOf(old, new)) {
        assertEquals<Any>(result, run(command).mapLeft { if (it is Failure.Unexpected) it.cause::class.simpleName else it })
      }
      // The pipeline also recorded the join itself as a step.
      assertEquals(ranBefore.filterNot { (name, _) -> name.startsWith("parallelJoin") }.toSet(), ranAfter.toSet())
      assertEquals(sentBefore.sent, sentAfter.sent)
    }
  }
}

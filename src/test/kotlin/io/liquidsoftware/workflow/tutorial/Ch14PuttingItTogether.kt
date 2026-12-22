@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.tutorial.ch14

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.ensureNotNull
import arrow.core.raise.ensure
import arrow.resilience.Schedule
import io.liquidsoftware.workflow.BaseEvent
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.UseCaseContext
import io.liquidsoftware.workflow.pipeline.Pipeline
import io.liquidsoftware.workflow.pipeline.UseCaseConfig
import io.liquidsoftware.workflow.pipeline.UseCaseSummary
import io.liquidsoftware.workflow.pipeline.Workflow
import io.liquidsoftware.workflow.pipeline.mapError
import io.liquidsoftware.workflow.pipeline.mapInput
import io.liquidsoftware.workflow.pipeline.pipeline
import io.liquidsoftware.workflow.pipeline.retry
import io.liquidsoftware.workflow.pipeline.timeout
import io.liquidsoftware.workflow.pipeline.useCase
import io.liquidsoftware.workflow.pipeline.useCaseConfig
import io.liquidsoftware.workflow.pipeline.workflow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest

// Tutorial chapter 14: docs/tutorial/14-putting-it-together.md

// ---- Public input and output ----------------------------------------------------------------

// The caller picks the order id, so a retried request can be recognised.

data class PlaceOrder(val orderId: String, val customerId: String, val items: List<LineItem>, val cardToken: String, val express: Boolean = false)
data class LineItem(val sku: String, val quantity: Int)
data class OrderDto(val orderId: String, val total: Long, val trackingNumber: String)

// ---- State ----------------------------------------------------------------------------------

data class Cart(val orderId: String, val customerId: String, val items: List<LineItem>, val cardToken: String, val express: Boolean)
data class Customer(val id: String, val email: String, val member: Boolean)
data class PricedOrder(val cart: Cart, val customer: Customer, val total: Long)
data class PaidOrder(val order: PricedOrder, val chargeId: String)
data class Shipment(val paid: PaidOrder, val trackingNumber: String)

// ---- Events ---------------------------------------------------------------------------------

data class OrderPaid(val customerId: String, val chargeId: String) : BaseEvent()
data class OrderShipped(val trackingNumber: String) : BaseEvent()

// ---- Errors ---------------------------------------------------------------------------------

sealed interface OrderError {
  data object EmptyCart : OrderError
  data object InvalidQuantity : OrderError
  data class UnknownProduct(val sku: String) : OrderError
  data object UnknownCustomer : OrderError
  data class PaymentFailed(val error: PaymentError) : OrderError
}

sealed interface PaymentError {
  data object Declined : PaymentError
  data object Unavailable : PaymentError
  data object TimedOut : PaymentError
  data object KeyConflict : PaymentError
}

data class ApiError(val status: Int, val code: String)

fun toApiError(failure: Failure<OrderError>): ApiError = when (failure) {
  is Failure.Raised -> when (val error = failure.error) {
    OrderError.EmptyCart -> ApiError(400, "empty-cart")
    OrderError.InvalidQuantity -> ApiError(400, "invalid-quantity")
    is OrderError.UnknownProduct -> ApiError(404, "unknown-product")
    OrderError.UnknownCustomer -> ApiError(404, "unknown-customer")
    is OrderError.PaymentFailed -> when (error.error) {
      PaymentError.KeyConflict -> ApiError(409, "payment-conflict")
      PaymentError.Declined -> ApiError(402, "payment-declined")
      PaymentError.Unavailable, PaymentError.TimedOut -> ApiError(503, "payment-unavailable")
    }
  }
  is Failure.Unexpected -> ApiError(500, "internal")
}

// ---- Domain services: plain Kotlin and Arrow ------------------------------------------------

class Catalog(private val prices: Map<String, Long>) {
  context(_: Raise<OrderError>)
  fun total(items: List<LineItem>): Long =
    items.sumOf { ensureNotNull(prices[it.sku]) { OrderError.UnknownProduct(it.sku) } * it.quantity }
}

class Customers(private val known: Map<String, Customer>) {
  context(_: Raise<OrderError>)
  fun find(id: String): Customer = ensureNotNull(known[id]) { OrderError.UnknownCustomer }
}

// One payment per order, scoped to the customer.
data class PaymentKey(val customerId: String, val orderId: String)

// A fake provider for sequential retries and replays within a test.
class PaymentGateway(private var unavailableFor: Int = 0, private val loseFirstReply: Boolean = false) {
  var requests = 0
    private set
  private class Charge(val token: String, val amount: Long, val id: String)
  private val charges = mutableMapOf<PaymentKey, Charge>()
  val debits: Int get() = charges.size

  context(_: Raise<PaymentError>)
  suspend fun charge(key: PaymentKey, cardToken: String, amount: Long): String {
    requests++
    val previous = charges[key]
    if (previous != null) {
      ensure(previous.token == cardToken && previous.amount == amount) { PaymentError.KeyConflict }
      return previous.id
    }
    ensure(unavailableFor-- <= 0) { PaymentError.Unavailable }
    ensure(cardToken != "declined") { PaymentError.Declined }
    val id = "ch-${debits + 1}"
    charges[key] = Charge(cardToken, amount, id)
    if (loseFirstReply && requests == 1) awaitCancellation()
    return id
  }
}

class Mailer {
  val sent = mutableListOf<String>()
  suspend fun send(to: String, subject: String) { sent += "$to: $subject" }
}

// ---- Reusable steps -------------------------------------------------------------------------

fun loadCustomer(customers: Customers): Workflow<Cart, Customer, OrderError> =
  workflow("load-customer") { cart -> customers.find(cart.customerId) }

fun priceItems(catalog: Catalog): Workflow<Cart, Long, OrderError> =
  workflow("price-items") { cart -> catalog.total(cart.items) }

val memberDiscount: Workflow<PricedOrder, PricedOrder, Nothing> =
  workflow("member-discount") { order -> order.copy(total = order.total - order.total / 10) }

private val transient = Schedule.exponential<Failure<PaymentError>>(100.milliseconds)
  .and(Schedule.recurs(2))
  .doWhile { failure, _ ->
    failure == Failure.Raised(PaymentError.Unavailable) || failure == Failure.Raised(PaymentError.TimedOut)
  }

fun chargeCard(gateway: PaymentGateway): Workflow<PricedOrder, PaidOrder, OrderError> =
  workflow<PricedOrder, PaidOrder, PaymentError>("charge-card") { order ->
    val key = PaymentKey(order.customer.id, order.cart.orderId)
    val chargeId = gateway.charge(key, order.cart.cardToken, order.total)
    emit(OrderPaid(order.customer.id, chargeId))
    PaidOrder(order, chargeId)
  }
    .timeout(2.seconds) { PaymentError.TimedOut }
    .retry(transient)
    .mapError { OrderError.PaymentFailed(it) }

val expressShipping: Workflow<PaidOrder, Shipment, Nothing> =
  workflow("express-shipping") { paid -> Shipment(paid, "EXP-${paid.chargeId}").also { emit(OrderShipped(it.trackingNumber)) } }

val standardShipping: Workflow<PaidOrder, Shipment, Nothing> =
  workflow("standard-shipping") { paid -> Shipment(paid, "STD-${paid.chargeId}").also { emit(OrderShipped(it.trackingNumber)) } }

fun sendReceipt(mailer: Mailer): Workflow<Customer, Unit, Nothing> =
  workflow("send-receipt") { customer -> mailer.send(customer.email, "Your order is on its way") }

// A named section: everything after payment.
fun fulfil(mailer: Mailer): Pipeline<PaidOrder, OrderError, Shipment> =
  pipeline<PaidOrder, OrderError>()
    .branch(ifTrue = expressShipping, ifFalse = standardShipping) { paid -> paid.order.cart.express }
    .thenLaunch(sendReceipt(mailer).mapInput { shipment: Shipment -> shipment.paid.order.customer }, timeout = 5.seconds)

// ---- The use case ---------------------------------------------------------------------------

class Services(
  val catalog: Catalog,
  val customers: Customers,
  val gateway: PaymentGateway,
  val mailer: Mailer,
)

fun placeOrder(services: Services, config: UseCaseConfig): UseCase<PlaceOrder, ApiError, OrderDto> =
  useCase("PlaceOrder", errors = ::toApiError, config = config) {
    startWith { command ->
      ensure(command.items.isNotEmpty()) { OrderError.EmptyCart }
      ensure(command.items.all { it.quantity > 0 }) { OrderError.InvalidQuantity }
      Cart(command.orderId, command.customerId, command.items, command.cardToken, command.express)
    }
      .parallelJoin(loadCustomer(services.customers), priceItems(services.catalog)) { customer, total ->
        PricedOrder(this, customer, total)
      }
      .thenIf(memberDiscount) { order -> order.customer.member }
      .then(chargeCard(services.gateway))
      .then(fulfil(services.mailer))
      .result { shipment -> OrderDto(shipment.paid.order.cart.orderId, shipment.paid.order.total, shipment.trackingNumber) }
      .logging {
        success { (shipment) -> field("express", shipment.paid.order.cart.express) }
      }
  }

// For a dependency injection container that wants one type per use case.
class PlaceOrderUseCase(services: Services, config: UseCaseConfig) :
  UseCase<PlaceOrder, ApiError, OrderDto> by placeOrder(services, config)

// A caller depends on the UseCase type, not on how it is built.
class OrderController(private val placeOrder: UseCase<PlaceOrder, ApiError, OrderDto>) {
  suspend fun post(command: PlaceOrder, requestId: String): Pair<Int, Any> =
    placeOrder(command, UseCaseContext.of(UseCaseContext.CORRELATION_ID to requestId)).fold(
      ifLeft = { error -> error.status to error.code },
      ifRight = { dto -> 201 to dto },
    )
}

class Ch14PuttingItTogetherTest {
  private val alice = Customer("alice", "alice@example.com", member = true)
  private val bob = Customer("bob", "bob@example.com", member = false)
  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  private fun services(gateway: PaymentGateway = PaymentGateway()) = Services(
    Catalog(mapOf("book" to 1_500L, "pen" to 250L)),
    Customers(mapOf("alice" to alice, "bob" to bob)),
    gateway,
    Mailer(),
  )

  @Test
  fun `places an order end to end`() = runTest {
    val services = services(PaymentGateway(unavailableFor = 1))
    val useCase = PlaceOrderUseCase(services, config)

    val result = useCase(PlaceOrder("o-1", "alice", listOf(LineItem("book", 2)), "tok", express = true))

    assertEquals(Either.Right(OrderDto("o-1", 2_700, "EXP-ch-1")), result)
    assertEquals(listOf("alice@example.com: Your order is on its way"), services.mailer.sent)
    assertEquals(
      setOf(
        "load-customer", "price-items", "parallelJoin(load-customer,price-items)",
        "member-discount", "charge-card", "express-shipping", "send-receipt",
      ),
      summaries.single().executions.map { it.workflowId }.toSet(),
    )
  }

  @Test
  fun `rejects a zero quantity before payment`() = runTest { assertInvalidQuantity(0) }

  @Test
  fun `rejects a negative quantity before payment`() = runTest { assertInvalidQuantity(-1) }

  private suspend fun assertInvalidQuantity(quantity: Int) {
    val services = services()
    val items = listOf(LineItem("pen", 2), LineItem("pen", quantity))
    val result = placeOrder(services, config)(PlaceOrder("o-1", "bob", items, "tok"))

    assertEquals(Either.Left(ApiError(400, "invalid-quantity")), result)
    assertEquals(0, services.gateway.requests)
    assertEquals(emptyList(), services.mailer.sent)
  }

  @Test
  fun `retry after a lost reply reuses the original charge`() = runTest {
    val gateway = PaymentGateway(loseFirstReply = true)
    val run = placeOrder(services(gateway), config)
    val result = run(PlaceOrder("o-1", "bob", listOf(LineItem("pen", 1)), "tok"))

    assertEquals(2, gateway.requests)
    assertEquals(1, gateway.debits)
    assertEquals(Either.Right(OrderDto("o-1", 250, "STD-ch-1")), result)
    assertEquals(1, summaries.single().executions.count { it.workflowId == "charge-card" })
  }

  @Test
  fun `only the same customer and order reuse a charge`() = runTest {
    val gateway = PaymentGateway()
    val run = placeOrder(services(gateway), config)
    val command = PlaceOrder("o-1", "bob", listOf(LineItem("pen", 1)), "tok")

    val first = run(command)
    assertEquals(Either.Right(OrderDto("o-1", 250, "STD-ch-1")), first)
    assertEquals(first, run(command))
    assertEquals(Either.Right(OrderDto("o-2", 250, "STD-ch-2")), run(command.copy(orderId = "o-2")))
    assertEquals(Either.Right(OrderDto("o-1", 225, "STD-ch-3")), run(command.copy(customerId = "alice")))
    assertEquals(3, gateway.debits)
  }

  @Test
  fun `a changed payment cannot reuse a previous charge`() = runTest {
    val gateway = PaymentGateway()
    val run = placeOrder(services(gateway), config)
    val command = PlaceOrder("o-1", "bob", listOf(LineItem("pen", 1)), "tok")

    assertEquals(Either.Right(OrderDto("o-1", 250, "STD-ch-1")), run(command))
    assertEquals(Either.Left(ApiError(409, "payment-conflict")), run(command.copy(items = listOf(LineItem("pen", 2)))))
    assertEquals(Either.Left(ApiError(409, "payment-conflict")), run(command.copy(cardToken = "other")))
    assertEquals(3, gateway.requests)
    assertEquals(1, gateway.debits)
  }

  @Test
  fun `maps every failure to an API error`() = runTest {
    val dependencies = services()
    val useCase = placeOrder(dependencies, config)

    assertEquals(Either.Left(ApiError(400, "empty-cart")), useCase(PlaceOrder("o-1", "bob", emptyList(), "tok")))
    assertEquals(Either.Left(ApiError(404, "unknown-customer")), useCase(PlaceOrder("o-1", "eve", listOf(LineItem("pen", 1)), "tok")))
    assertEquals(Either.Left(ApiError(402, "payment-declined")), useCase(PlaceOrder("o-1", "bob", listOf(LineItem("pen", 1)), "declined")))
    assertEquals(1, dependencies.gateway.requests)
    assertEquals(0, dependencies.gateway.debits)
    assertEquals(emptyList(), dependencies.mailer.sent)
    assertEquals(
      Either.Left(ApiError(503, "payment-unavailable")),
      placeOrder(services(PaymentGateway(unavailableFor = 5)), config)(PlaceOrder("o-1", "bob", listOf(LineItem("pen", 1)), "tok")),
    )
  }

  @Test
  fun `callers test against a fake use case`() = runTest {
    val controller = OrderController(UseCase { _, _ -> Either.Left(ApiError(503, "payment-unavailable")) })

    assertEquals(503 to "payment-unavailable", controller.post(PlaceOrder("o-1", "bob", emptyList(), "tok"), "req-1"))
  }
}

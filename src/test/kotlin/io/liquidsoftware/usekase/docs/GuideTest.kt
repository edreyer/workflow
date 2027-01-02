package io.liquidsoftware.usekase.docs.guide

import arrow.core.Either
import arrow.core.NonEmptyList
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.ensure
import arrow.core.raise.context.ensureNotNull
import arrow.core.raise.context.raise
import arrow.core.raise.context.withError
import arrow.core.raise.context.zipOrAccumulate
import arrow.resilience.Schedule
import io.liquidsoftware.usekase.Event
import io.liquidsoftware.usekase.Failure
import io.liquidsoftware.usekase.Outcome
import io.liquidsoftware.usekase.UseCase
import io.liquidsoftware.usekase.UseCaseConfig
import io.liquidsoftware.usekase.UseCaseContext
import io.liquidsoftware.usekase.UseCaseScope
import io.liquidsoftware.usekase.UseCaseSummary
import io.liquidsoftware.usekase.recover
import io.liquidsoftware.usekase.retry
import io.liquidsoftware.usekase.useCase
import io.liquidsoftware.usekase.useCaseConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

// The examples in Readme.md and docs/guide.md. DocSnippetsTest checks that the pages match this file.

// ---- The domain: plain Kotlin and Arrow, without this library -------------------------------

data class PlaceOrder(
  val orderId: String,
  val customerId: String,
  val items: List<Item>,
  val cardToken: String,
  val coupon: String? = null,
)
data class Item(val sku: String, val quantity: Int)
data class Customer(val id: String, val email: String, val member: Boolean)
data class OrderDto(val orderId: String, val total: Long)
data class OrderPlaced(val orderId: String, val total: Long) : Event

sealed interface OrderError {
  data object EmptyOrder : OrderError
  data object UnknownCustomer : OrderError
  data object UnknownCoupon : OrderError
  data class OutOfStock(val sku: String) : OrderError
  data class PaymentFailed(val error: PaymentError) : OrderError
}

enum class PaymentError { Declined, Unavailable }

class Customers(private val known: Map<String, Customer>) {
  context(_: Raise<OrderError>)
  suspend fun find(id: String): Customer = ensureNotNull(known[id]) { OrderError.UnknownCustomer }
}

class Catalog {
  suspend fun price(items: List<Item>): Long = items.sumOf { it.quantity * 1_000L }

  context(_: Raise<OrderError>)
  suspend fun discount(coupon: String, price: Long): Long =
    if (coupon == "TEN") price / 10 else raise(OrderError.UnknownCoupon)
}

class Stock(private val soldOut: Set<String> = emptySet()) {
  val reserved = mutableListOf<String>()

  context(_: Raise<OrderError>)
  suspend fun reserve(item: Item): String =
    if (item.sku in soldOut) raise(OrderError.OutOfStock(item.sku)) else item.sku.also { reserved += it }

  suspend fun release(reservation: String) { reserved -= reservation }
}

class Payments(private var unavailableFor: Int = 0, private val hangs: Boolean = false) {
  val charges = mutableMapOf<String, Long>()

  context(_: Raise<PaymentError>)
  suspend fun charge(orderId: String, cardToken: String, amount: Long): String {
    if (hangs) awaitCancellation()
    if (unavailableFor-- > 0) raise(PaymentError.Unavailable)
    if (cardToken == "declined") raise(PaymentError.Declined)
    charges[orderId] = amount
    return orderId
  }

  suspend fun refund(chargeId: String) { charges -= chargeId }
}

class Orders(private val down: Boolean = false) {
  val saved = mutableMapOf<String, OrderDto>()
  suspend fun find(orderId: String): OrderDto? = saved[orderId]
  suspend fun save(order: OrderDto) { check(!down) { "database is down" }; saved[order.orderId] = order }
}

class Mailer {
  val sent = mutableListOf<String>()
  suspend fun sendReceipt(to: String, order: OrderDto) { sent += "$to ${order.orderId}" }
}

// ---- Readme.md ------------------------------------------------------------------------------

class UnknownCustomerException : RuntimeException()
fun interface CardGateway { suspend fun charge(orderId: String, cardToken: String, amount: Long) }

class CustomerService(private val known: Map<String, Customer>) {
  suspend fun find(id: String): Customer = known[id] ?: throw UnknownCustomerException()
}

class DiscountService(private val customerService: CustomerService) {
  suspend fun apply(customerId: String, price: Long): Long =
    if (customerService.find(customerId).member) price * 9 / 10 else price
}

class PricingService(private val catalogService: Catalog, private val discountService: DiscountService) {
  suspend fun total(customerId: String, items: List<Item>): Long =
    discountService.apply(customerId, catalogService.price(items))
}

class PaymentService(private val customerService: CustomerService, private val cardGateway: CardGateway) {
  suspend fun charge(orderId: String, customerId: String, cardToken: String, amount: Long) {
    val _ = customerService.find(customerId)
    cardGateway.charge(orderId, cardToken, amount)
  }
}

class OrderService(
  private val pricingService: PricingService,
  private val paymentService: PaymentService,
  private val orderRepository: Orders,
) {
  suspend fun placeOrder(command: PlaceOrder): OrderDto {
    // PricingService → CatalogService
    //                → DiscountService → CustomerService (throws when the customer is unknown)
    val total = pricingService.total(command.customerId, command.items)

    // PaymentService → CustomerService (loads the same customer again)
    //                → CardGateway (throws when the card is declined)
    paymentService.charge(command.orderId, command.customerId, command.cardToken, total)

    val order = OrderDto(command.orderId, total)
    orderRepository.save(order) // if this throws, the customer has paid for nothing
    return order
  }
}

fun readmePlaceOrder(customers: Customers, catalog: Catalog, payments: Payments, orders: Orders) =
  useCase("PlaceOrder") { command: PlaceOrder ->
    val customer = step("load-customer") { customers.find(command.customerId) }
    val price = step("price-items") { catalog.price(command.items) }
    val total = if (customer.member) price * 9 / 10 else price
    step("charge-card", undo = { chargeId -> payments.refund(chargeId) }) {
      withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, total) }
    }
    val order = OrderDto(command.orderId, total)
    step("save-order") { orders.save(order) }
    order
  }

// ---- docs/guide.md: write a use case --------------------------------------------------------

object First {
  fun placeOrder(catalog: Catalog, orders: Orders): UseCase<PlaceOrder, Failure<OrderError>, OrderDto> =
    useCase("PlaceOrder") { command ->
      ensure(command.items.isNotEmpty()) { OrderError.EmptyOrder }
      val price = step("price-items") { catalog.price(command.items) }
      val order = OrderDto(command.orderId, price)
      step("save-order") { orders.save(order) }
      order
    }

  class PlaceOrderUseCase(catalog: Catalog, orders: Orders) :
    UseCase<PlaceOrder, Failure<OrderError>, OrderDto> by placeOrder(catalog, orders)
}

// ---- docs/guide.md: errors ------------------------------------------------------------------

data class ApiError(val status: Int, val code: String)

fun toApiError(failure: Failure<OrderError>): ApiError = when (failure) {
  is Failure.Raised -> when (failure.error) {
    OrderError.EmptyOrder -> ApiError(400, "empty-order")
    OrderError.UnknownCustomer -> ApiError(404, "unknown-customer")
    OrderError.UnknownCoupon -> ApiError(400, "unknown-coupon")
    is OrderError.OutOfStock -> ApiError(409, "out-of-stock")
    is OrderError.PaymentFailed -> ApiError(402, "payment-failed")
  }
  is Failure.Unexpected -> ApiError(500, "internal")
}

object Errors {
  fun placeOrder(catalog: Catalog, customers: Customers): UseCase<PlaceOrder, ApiError, OrderDto> =
    useCase("PlaceOrder", errors = ::toApiError) { command ->
      val customer = step("load-customer") { customers.find(command.customerId) }
      val price = step("price-items") { catalog.price(command.items) }
      val discount = recover({ step("apply-coupon") { catalog.discount(command.coupon.orEmpty(), price) } }) { _: OrderError -> 0L }
      OrderDto("${command.orderId}-${customer.id}", price - discount)
    }
}

data class SignupForm(val email: String, val phone: String)
data class Signup(val email: String, val phone: String)
enum class Problem { NoEmail, NoPhone }
sealed interface SignupError { data class Invalid(val problems: List<Problem>) : SignupError }

object Collecting {
  context(_: Raise<Problem>)
  private fun validEmail(value: String): String = value.also { ensure('@' in it) { Problem.NoEmail } }

  context(_: Raise<Problem>)
  private fun validPhone(value: String): String = value.also { ensure(it.any(Char::isDigit)) { Problem.NoPhone } }

  val signUp = useCase("SignUp") { form: SignupForm ->
    val signup = withError({ problems: NonEmptyList<Problem> -> SignupError.Invalid(problems) }) {
      zipOrAccumulate({ validEmail(form.email) }, { validPhone(form.phone) }, ::Signup)
    }
    signup
  }
}

// ---- docs/guide.md: choices, loops and finishing early --------------------------------------

object Choices {
  fun placeOrder(catalog: Catalog, customers: Customers, orders: Orders, payments: Payments) =
    useCase("PlaceOrder", errors = ::toApiError) { command: PlaceOrder ->
      val existing = step("find-order") { orders.find(command.orderId) }
      if (existing != null) return@useCase existing

      val customer = step("load-customer") { customers.find(command.customerId) }
      val price = step("price-items") { catalog.price(command.items) }
      val total = when {
        customer.member -> step("member-discount") { price * 9 / 10 }
        command.coupon != null -> step("apply-coupon") { price - catalog.discount(command.coupon, price) }
        else -> price
      }
      chargeCard(payments, command, total)
      OrderDto(command.orderId, total).also { step("save-order") { orders.save(it) } }
    }

  @IgnorableReturnValue
  context(_: Raise<OrderError>)
  suspend fun UseCaseScope.chargeCard(payments: Payments, command: PlaceOrder, total: Long): String =
    step("charge-card") {
      withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, total) }
    }
}

// ---- docs/guide.md: parallel and background work --------------------------------------------

object AtOnce {
  fun placeOrder(catalog: Catalog, customers: Customers, stock: Stock, mailer: Mailer, config: UseCaseConfig) =
    useCase("PlaceOrder", config = config) { command: PlaceOrder ->
      val (customer, price) = parallel(
        { step("load-customer") { customers.find(command.customerId) } },
        { step("price-items") { catalog.price(command.items) } },
      )
      parallel(command.items) { item -> step("reserve-stock") { stock.reserve(item) } }
      val order = OrderDto(command.orderId, price)
      launch("send-receipt", timeout = 5.seconds) { mailer.sendReceipt(customer.email, order) }
      order
    }
}

// ---- docs/guide.md: time limits, retries and undo -------------------------------------------

object Undo {
  private val whenUnavailable = Schedule.exponential<PaymentError>(100.milliseconds)
    .and(Schedule.recurs(2))
    .doWhile { error, _ -> error == PaymentError.Unavailable }

  @IgnorableReturnValue
  context(_: Raise<OrderError>)
  suspend fun UseCaseScope.chargeCard(payments: Payments, command: PlaceOrder, total: Long): String =
    step("charge-card", undo = { chargeId -> payments.refund(chargeId) }) {
      withError(OrderError::PaymentFailed) {
        retry(whenUnavailable) {
          withTimeoutOrNull(2.seconds) { payments.charge(command.orderId, command.cardToken, total) }
            ?: raise(PaymentError.Unavailable)
        }
      }
    }

  fun placeOrder(catalog: Catalog, stock: Stock, payments: Payments, orders: Orders, config: UseCaseConfig) =
    useCase("PlaceOrder", config = config) { command: PlaceOrder ->
      val price = step("price-items") { catalog.price(command.items) }
      parallel(command.items) { item ->
        step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(item) }
      }
      chargeCard(payments, command, price)
      val order = OrderDto(command.orderId, price)
      step("save-order") { orders.save(order) }
      emit(OrderPlaced(order.orderId, order.total))
      order
    }
}

object Fallback {
  fun placeOrder(stock: Stock) = useCase<_, OrderError, _>("PlaceOrder") { command: PlaceOrder ->
    val status = recover({
      undoOnFailure {
        parallel(command.items) { item ->
          step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(item) }
        }
        "ready to ship"
      }
    }) { _: OrderError -> "back-ordered" }
    status
  }
}

// ---- docs/guide.md: see what happened -------------------------------------------------------

object Observing {
  interface EventBus { suspend fun publish(event: Event) }
  interface Metrics { fun record(summary: UseCaseSummary) }

  fun appConfig(bus: EventBus, metrics: Metrics): UseCaseConfig = useCaseConfig {
    onEvents { events -> events.forEach { bus.publish(it) } }
    onSummary { summary -> metrics.record(summary) }
    launchTimeout(10.seconds)
  }

  suspend fun handle(placeOrder: UseCase<PlaceOrder, ApiError, OrderDto>, command: PlaceOrder, requestId: String) =
    placeOrder(command, UseCaseContext.of(UseCaseContext.CORRELATION_ID to requestId))
}

class FailureCounter : Observing.Metrics {
  val failures = mutableMapOf<String, Int>()
  override fun record(summary: UseCaseSummary) {
    summary.errorType?.let { failures[it] = (failures[it] ?: 0) + 1 }
  }
}

// ---- Tests ----------------------------------------------------------------------------------

class GuideTest {
  private val alice = Customer("alice", "alice@example.com", member = true)
  private val bob = Customer("bob", "bob@example.com", member = false)
  private val customers = Customers(mapOf("alice" to alice, "bob" to bob))
  private val catalog = Catalog()
  private val order = PlaceOrder("o-1", "bob", listOf(Item("book", 2), Item("pen", 1)), "tok")
  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  @Test
  fun `README, a member pays less`() = runTest {
    val payments = Payments()
    val customerService = CustomerService(mapOf("alice" to alice))
    val service = OrderService(
      PricingService(catalog, DiscountService(customerService)),
      PaymentService(customerService) { _, _, _ -> },
      Orders(),
    )

    assertEquals(OrderDto("o-1", 2_700), service.placeOrder(order.copy(customerId = "alice")))
    assertEquals(Either.Right(OrderDto("o-1", 2_700)), readmePlaceOrder(customers, catalog, payments, Orders())(order.copy(customerId = "alice")))
    assertEquals(2_700, payments.charges["o-1"])
  }

  @Test
  fun `README, a failed save refunds the charge`() = runTest {
    val payments = Payments()

    assertIs<Failure.Unexpected>(readmePlaceOrder(customers, catalog, payments, Orders(down = true))(order).leftOrNull())
    assertEquals(emptyMap(), payments.charges)
  }

  @Test
  fun `the first use case`() = runTest {
    val orders = Orders()
    val placeOrder = First.PlaceOrderUseCase(catalog, orders)
    val command = order
    val result: Either<Failure<OrderError>, OrderDto> = placeOrder(command)

    assertEquals(Either.Right(OrderDto("o-1", 3_000)), result)
    assertEquals(Either.Left(Failure.Raised(OrderError.EmptyOrder)), placeOrder(order.copy(items = emptyList())))
    assertEquals(setOf("o-1"), orders.saved.keys)
  }

  @Test
  fun `errors are mapped, and a bad coupon is ignored`() = runTest {
    val placeOrder = Errors.placeOrder(catalog, customers)

    assertEquals(Either.Right(OrderDto("o-1-bob", 2_700)), placeOrder(order.copy(coupon = "TEN")))
    assertEquals(Either.Right(OrderDto("o-1-bob", 3_000)), placeOrder(order.copy(coupon = "OLD")))
    assertEquals(Either.Left(ApiError(404, "unknown-customer")), placeOrder(order.copy(customerId = "eve")))
  }

  @Test
  fun `every problem in a form is reported`() = runTest {
    assertEquals(Either.Right(Signup("a@b.c", "555")), Collecting.signUp(SignupForm("a@b.c", "555")))
    assertEquals(
      Either.Left(Failure.Raised(SignupError.Invalid(listOf(Problem.NoEmail, Problem.NoPhone)))),
      Collecting.signUp(SignupForm("", "")),
    )
  }

  @Test
  fun `choices, and an order that was already placed`() = runTest {
    val payments = Payments()
    val placeOrder = Choices.placeOrder(catalog, customers, Orders(), payments)

    assertEquals(Either.Right(OrderDto("o-1", 2_700)), placeOrder(order.copy(customerId = "alice")))
    assertEquals(Either.Right(OrderDto("o-1", 2_700)), placeOrder(order.copy(cardToken = "declined")))
    assertEquals(1, payments.charges.size)
    assertEquals(Either.Left(ApiError(400, "unknown-coupon")), placeOrder(order.copy(orderId = "o-2", coupon = "OLD")))
    assertEquals(Either.Left(ApiError(402, "payment-failed")), placeOrder(order.copy(orderId = "o-3", cardToken = "declined")))
  }

  @Test
  fun `parallel and background work`() = runTest {
    val mailer = Mailer()
    val placeOrder = AtOnce.placeOrder(catalog, customers, Stock(soldOut = setOf("lamp")), mailer, config)

    assertEquals(Either.Right(OrderDto("o-1", 3_000)), placeOrder(order))
    assertEquals(listOf("bob@example.com o-1"), mailer.sent)
    assertEquals(
      Either.Left(Failure.Raised(OrderError.OutOfStock("lamp"))),
      placeOrder(order.copy(items = listOf(Item("book", 1), Item("lamp", 1)))),
    )
  }

  @Test
  fun `a retried charge is recorded as one step`() = runTest {
    val placeOrder = Undo.placeOrder(catalog, Stock(), Payments(unavailableFor = 2), Orders(), config)

    assertEquals(Either.Right(OrderDto("o-1", 3_000)), placeOrder(order))
    assertEquals(1, summaries.single().steps.count { it.name == "charge-card" })
    assertEquals(1, summaries.single().eventsCount)
  }

  @Test
  fun `a back order leaves nothing reserved`() = runTest {
    val items = listOf(Item("book", 1), Item("lamp", 1))
    val (full, half) = Stock() to Stock(soldOut = setOf("lamp"))

    assertEquals(Either.Right("ready to ship"), Fallback.placeOrder(full)(order.copy(items = items)))
    assertEquals(listOf("book", "lamp"), full.reserved)
    assertEquals(Either.Right("back-ordered"), Fallback.placeOrder(half)(order.copy(items = items)))
    assertEquals(emptyList(), half.reserved)
  }

  @Test
  fun `undo leaves nothing reserved or charged`() = runTest {
    val hangs = PaymentError.Unavailable
    for ((payments, orders, expected) in listOf(
      Triple(Payments(), Orders(down = true), null),
      Triple(Payments(hangs = true), Orders(), Failure.Raised(OrderError.PaymentFailed(hangs))),
    )) {
      val stock = Stock()
      val result = Undo.placeOrder(catalog, stock, payments, orders, config)(order)

      if (expected != null) assertEquals(expected, result.leftOrNull()) else assertIs<Failure.Unexpected>(result.leftOrNull())
      assertEquals(emptyList(), stock.reserved)
      assertEquals(emptyMap(), payments.charges)
    }
  }

  @Test
  fun `events, metrics and the correlation ID`() = runTest {
    val published = mutableListOf<Event>()
    val config = Observing.appConfig(
      object : Observing.EventBus { override suspend fun publish(event: Event) { published += event } },
      object : Observing.Metrics { override fun record(summary: UseCaseSummary) { summaries += summary } },
    )
    val placeOrder = Undo.placeOrder(catalog, Stock(), Payments(), Orders(), config)
    val mapped = UseCase<PlaceOrder, ApiError, OrderDto> { input, context -> placeOrder(input, context).mapLeft(::toApiError) }

    assertEquals(Either.Right(OrderDto("o-1", 3_000)), Observing.handle(mapped, order, "req-1"))
    assertEquals(listOf<Event>(OrderPlaced("o-1", 3_000)), published)
    assertEquals("req-1", summaries.single().correlationId)
    assertEquals(Outcome.Succeeded, summaries.single().outcome)
  }
}

/** How a reader tests their own use case, as shown in the guide. */
class PlaceOrderTest {
  private val order = PlaceOrder("o-1", "bob", listOf(Item("book", 1)), "tok")

  @Test
  fun `a failed save refunds the charge`() = runTest {
    val payments = Payments()
    val summaries = mutableListOf<UseCaseSummary>()
    val config = useCaseConfig { onSummary { summaries += it } }
    val placeOrder = Undo.placeOrder(Catalog(), Stock(), payments, Orders(down = true), config)

    assertIs<Failure.Unexpected>(placeOrder(order).leftOrNull())
    assertEquals(emptyMap(), payments.charges)
    assertEquals("save-order", summaries.single().stoppedAt)
  }

  @Test
  fun `failures are counted by error type`() = runTest {
    val metrics = FailureCounter()
    val config = useCaseConfig { onSummary { metrics.record(it) } }
    val soldOut = useCase<Unit, OrderError, Unit>("PlaceOrder", config = config) { raise(OrderError.OutOfStock("lamp")) }

    val _ = soldOut(Unit)
    assertEquals(mapOf("OutOfStock" to 1), metrics.failures)
  }

  @Test
  fun `an unknown customer is a domain error`() = runTest {
    val customers = Customers(emptyMap())

    assertEquals(Either.Left(OrderError.UnknownCustomer), either<OrderError, _> { customers.find("eve") })
  }

  @Test
  fun `the controller answers 409 when stock ran out`() = runTest {
    val outOfStock = UseCase<PlaceOrder, ApiError, OrderDto> { _, _ -> Either.Left(ApiError(409, "out-of-stock")) }

    assertEquals(409, OrderController(outOfStock).post(order))
  }
}

class OrderController(private val placeOrder: UseCase<PlaceOrder, ApiError, OrderDto>) {
  suspend fun post(command: PlaceOrder): Int = placeOrder(command).fold({ it.status }, { 201 })
}

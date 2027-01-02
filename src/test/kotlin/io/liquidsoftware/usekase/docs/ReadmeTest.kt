package io.liquidsoftware.usekase.docs.readme

import arrow.core.Either
import arrow.core.raise.context.withError
import io.liquidsoftware.usekase.Event
import io.liquidsoftware.usekase.Failure
import io.liquidsoftware.usekase.UseCase
import io.liquidsoftware.usekase.UseCaseConfig
import io.liquidsoftware.usekase.UseCaseSummary
import io.liquidsoftware.usekase.docs.guide.Catalog
import io.liquidsoftware.usekase.docs.guide.Customer
import io.liquidsoftware.usekase.docs.guide.Customers
import io.liquidsoftware.usekase.docs.guide.Item
import io.liquidsoftware.usekase.docs.guide.Observing.Metrics
import io.liquidsoftware.usekase.docs.guide.OrderDto
import io.liquidsoftware.usekase.docs.guide.OrderError
import io.liquidsoftware.usekase.docs.guide.OrderPlaced
import io.liquidsoftware.usekase.docs.guide.Orders
import io.liquidsoftware.usekase.docs.guide.Payments
import io.liquidsoftware.usekase.docs.guide.PlaceOrder
import io.liquidsoftware.usekase.docs.guide.Stock
import io.liquidsoftware.usekase.useCase
import io.liquidsoftware.usekase.useCaseConfig
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory

// The examples in Readme.md: for each problem, how it's often done and how a use case does it. DocSnippetsTest checks
// that the page matches this file and GuideTest, which has the domain classes.

// ---- Often: services that call services -----------------------------------------------------

class UnknownCustomerException : RuntimeException()
class CardDeclinedException : RuntimeException()

class CustomerService(private val known: Map<String, Customer>) {
  suspend fun find(id: String): Customer = known[id] ?: throw UnknownCustomerException()
}

class CatalogService {
  suspend fun price(items: List<Item>): Long = items.sumOf { it.quantity * 1_000L }
}

class PricingService(
  private val catalogService: CatalogService,
  private val discountService: DiscountService,
) {
  suspend fun total(customerId: String, items: List<Item>): Long =
    discountService.apply(customerId, catalogService.price(items))
}

class DiscountService(private val customerService: CustomerService) {
  suspend fun apply(customerId: String, price: Long): Long =
    if (customerService.find(customerId).member) price * 9 / 10 else price
}

class CardGateway {
  val charges = mutableMapOf<String, Long>()
  suspend fun charge(orderId: String, email: String, cardToken: String, amount: Long): String {
    if (cardToken == "declined") throw CardDeclinedException()
    charges[orderId] = amount
    return orderId
  }
  suspend fun refund(chargeId: String) { delay(1); charges -= chargeId }
}

class PaymentService(private val customerService: CustomerService, private val cardGateway: CardGateway) {
  suspend fun charge(orderId: String, customerId: String, cardToken: String, amount: Long): String =
    cardGateway.charge(orderId, customerService.find(customerId).email, cardToken, amount)
  suspend fun refund(chargeId: String) = cardGateway.refund(chargeId)
}

class StockService {
  val reserved = mutableListOf<Item>()
  suspend fun reserve(items: List<Item>): List<Item> = items.also { reserved += it }
  suspend fun release(reservation: List<Item>) { reserved -= reservation }
}

class OrderRepository(private val whileSaving: suspend () -> Unit = {}) {
  val saved = mutableListOf<OrderDto>()
  suspend fun save(order: OrderDto) { whileSaving(); saved += order }
}

class Mailer(private val down: Boolean = false) {
  suspend fun sendReceipt(to: String, order: OrderDto) { if (down) throw IOException("no answer for $to ${order.orderId}") }
}

class EventBus {
  val published = mutableListOf<Event>()
  suspend fun publish(event: Event) { published += event }
}

// ---- A use case is spread over services -----------------------------------------------------

class OrderService(
  private val pricingService: PricingService,
  private val paymentService: PaymentService,
  private val orderRepository: OrderRepository,
) {
  suspend fun placeOrder(command: PlaceOrder): OrderDto {
    // PricingService → CatalogService
    //                → DiscountService → CustomerService (throws when the customer is unknown)
    val total = pricingService.total(command.customerId, command.items)

    // PaymentService → CustomerService (loads the same customer again)
    //                → CardGateway (throws when the card is declined)
    paymentService.charge(command.orderId, command.customerId, command.cardToken, total)

    val order = OrderDto(command.orderId, total)
    orderRepository.save(order)
    return order
  }
}

fun memberPrice(customer: Customer, price: Long): Long =
  if (customer.member) price * 9 / 10 else price

fun placeOrder(
  customers: Customers,
  catalog: Catalog,
  payments: Payments,
  orders: Orders,
): UseCase<PlaceOrder, Failure<OrderError>, OrderDto> =
  useCase("PlaceOrder") { command: PlaceOrder ->
    val customer = step("load-customer") { customers.find(command.customerId) }
    val price = step("price-items") { catalog.price(command.items) }
    val total = memberPrice(customer, price)
    step("charge-card") {
      withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, total) }
    }
    val order = OrderDto(command.orderId, total)
    step("save-order") { orders.save(order) }
    order
  }

// ---- Callers can't see what can go wrong ----------------------------------------------------

class OrderController(private val orderService: OrderService) {
  suspend fun post(command: PlaceOrder): Int =
    try {
      orderService.placeOrder(command)
      201
    } catch (e: UnknownCustomerException) {
      404
    } catch (e: CardDeclinedException) {
      402
    } // What else can it throw? Read every service to find out.
}

// ---- A failure halfway leaves a mess --------------------------------------------------------

class CleanupByHand(
  private val stockService: StockService,
  private val paymentService: PaymentService,
  private val orderRepository: OrderRepository,
) {
  suspend fun placeOrder(command: PlaceOrder, order: OrderDto) {
    val reservation = stockService.reserve(command.items)
    try {
      val chargeId =
        paymentService.charge(command.orderId, command.customerId, command.cardToken, order.total)
      try {
        orderRepository.save(order)
      } catch (e: Exception) {
        paymentService.refund(chargeId) // cancelled too if the caller gave up: no refund
        throw e
      }
    } catch (e: Exception) {
      stockService.release(reservation) // one more level for each step
      throw e
    }
  }
}

fun placeOrderWithUndo(stock: Stock, payments: Payments, save: suspend (OrderDto) -> Unit) =
  useCase("PlaceOrder") { command: PlaceOrder ->
    val order = OrderDto(command.orderId, 1_000)
    val orders = object { suspend fun save(order: OrderDto) = save(order) }
    for (item in command.items) {
      step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(item) }
    }
    step("charge-card", undo = { payments.refund(it) }) {
      withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, order.total) }
    }
    step("save-order") { orders.save(order) }
    order
  }

// ---- Nobody can tell what happened in production --------------------------------------------

class Timers { fun record(name: String, nanos: Long) { check(name.isNotEmpty() && nanos >= 0) } }

class LoggingByHand(private val paymentService: PaymentService, private val timers: Timers) {
  private val log = LoggerFactory.getLogger(LoggingByHand::class.java)

  suspend fun charge(command: PlaceOrder, total: Long) {
    val start = System.nanoTime()
    try {
      paymentService.charge(command.orderId, command.customerId, command.cardToken, total)
    } catch (e: Exception) {
      log.error("Charging the card failed", e)
      throw e
    } finally {
      timers.record("charge-card", System.nanoTime() - start)
    } // and the same again around every other call
  }
}

fun reportingConfig(metrics: Metrics): UseCaseConfig {
  val config = useCaseConfig { onSummary { summary -> metrics.record(summary) } }
  return config
}

// ---- Waiting for one thing after another ----------------------------------------------------

suspend fun loadByHand(customerService: CustomerService, catalogService: CatalogService, command: PlaceOrder): Pair<Customer, Long> {
  val (customer, price) = coroutineScope {
    val customer = async { customerService.find(command.customerId) }
    val price = async { catalogService.price(command.items) }
    customer.await() to price.await() // if one fails, the other is cancelled halfway
  }
  return customer to price
}

// ---- Side effects break the order, or announce one that doesn't exist -----------------------

class SideEffectsByHand(private val eventBus: EventBus, private val orderRepository: OrderRepository, private val mailer: Mailer) {
  suspend fun finish(customer: Customer, order: OrderDto) {
    eventBus.publish(OrderPlaced(order.orderId, order.total)) // if the save fails, this order never existed
    orderRepository.save(order)
    mailer.sendReceipt(customer.email, order) // if the mail server is down, a saved order looks failed
  }
}

fun finishOrder(customer: Customer, orders: Orders, mailer: Mailer, config: UseCaseConfig) =
  useCase<_, Nothing, _>("FinishOrder", config = config) { order: OrderDto ->
    emit(OrderPlaced(order.orderId, order.total))
    step("save-order") { orders.save(order) }
    launch("send-receipt", timeout = 5.seconds) { mailer.sendReceipt(customer.email, order) }
  }

// ---- Tests ----------------------------------------------------------------------------------

class ReadmeTest {
  private val alice = Customer("alice", "alice@example.com", member = true)
  private val customerService = CustomerService(mapOf("alice" to alice))
  private val gateway = CardGateway()
  private val paymentService = PaymentService(customerService, gateway)
  private val pricingService = PricingService(CatalogService(), DiscountService(customerService))
  private val command = PlaceOrder("o-1", "alice", listOf(Item("book", 2), Item("pen", 1)), "tok")
  private val order = OrderDto("o-1", 2_700)

  @Test
  fun `both versions charge a member the same`() = runTest {
    val payments = Payments()
    val placeOrder = placeOrder(Customers(mapOf("alice" to alice)), Catalog(), payments, Orders())

    assertEquals(order, OrderService(pricingService, paymentService, OrderRepository()).placeOrder(command))
    assertEquals(Either.Right(order), placeOrder(command))
    assertEquals(gateway.charges, payments.charges)
  }

  @Test
  fun `the discount needs no services to test`() {
    assertEquals(900, memberPrice(alice, 1_000))
  }

  @Test
  fun `the controller knows two exceptions`() = runTest {
    val controller = OrderController(OrderService(pricingService, paymentService, OrderRepository { error("down") }))

    assertEquals(404, controller.post(command.copy(customerId = "eve")))
    assertEquals(402, controller.post(command.copy(cardToken = "declined")))
    assertFailsWith<IllegalStateException> { controller.post(command) }
  }

  @Test
  fun `a failed save is cleaned up by hand and by undo`() = runTest {
    val (stockService, stock, payments) = Triple(StockService(), Stock(), Payments())

    assertFailsWith<IllegalStateException> {
      CleanupByHand(stockService, paymentService, OrderRepository { error("down") }).placeOrder(command, order)
    }
    assertIs<Failure.Unexpected>(placeOrderWithUndo(stock, payments) { error("down") }(command).leftOrNull())
    assertEquals(emptyList(), stockService.reserved)
    assertEquals(emptyList(), stock.reserved)
    assertEquals(emptyMap(), gateway.charges)
    assertEquals(emptyMap(), payments.charges)
  }

  @Test
  fun `only undo gives the money back when the caller gives up`() = runTest {
    val refunds = Payments()
    val byHand = launch {
      CleanupByHand(StockService(), paymentService, OrderRepository { awaitCancellation() }).placeOrder(command, order)
    }
    val withUndo = launch { val _ = placeOrderWithUndo(Stock(), refunds) { awaitCancellation() }(command) }
    runCurrent()
    assertEquals(listOf(1, 1), listOf(gateway.charges.size, refunds.charges.size))
    for (job in listOf(byHand, withUndo)) { job.cancel(); job.join() }

    assertEquals(1, gateway.charges.size)
    assertEquals(0, refunds.charges.size)
  }

  @Test
  fun `a run is reported`() = runTest {
    LoggingByHand(paymentService, Timers()).charge(command, 1_000)
    val summaries = mutableListOf<UseCaseSummary>()
    val config = reportingConfig(object : Metrics { override fun record(summary: UseCaseSummary) { summaries += summary } })

    assertEquals(Either.Right(Unit), finishOrder(alice, Orders(), Mailer(), config)(order))
    assertEquals(listOf("save-order", "send-receipt"), summaries.single().steps.map { it.name })
  }

  @Test
  fun `loading at the same time`() = runTest {
    assertEquals(alice to 3_000L, loadByHand(customerService, CatalogService(), command))
  }

  @Test
  fun `a receipt can't break an order, and a failed order is not announced`() = runTest {
    val (byHand, withEmit) = EventBus() to EventBus()
    val config = useCaseConfig { onEvents { events -> events.forEach { withEmit.publish(it) } } }
    val repository = OrderRepository()

    assertFailsWith<IOException> { SideEffectsByHand(byHand, repository, Mailer(down = true)).finish(alice, order) }
    assertEquals(listOf(order), repository.saved)
    assertEquals(Either.Right(Unit), finishOrder(alice, Orders(), Mailer(down = true), config)(order))

    val announced = listOf<Event>(OrderPlaced("o-1", 2_700))
    assertEquals(announced, withEmit.published)
    byHand.published.clear()
    withEmit.published.clear()
    assertFailsWith<IllegalStateException> {
      SideEffectsByHand(byHand, OrderRepository { error("down") }, Mailer()).finish(alice, order)
    }
    assertIs<Failure.Unexpected>(finishOrder(alice, Orders(down = true), Mailer(), config)(order).leftOrNull())
    assertEquals(announced, byHand.published)
    assertEquals(emptyList(), withEmit.published)
  }
}

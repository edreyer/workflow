package io.liquidsoftware.workflow.prototype.next.improvements

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.ensureNotNull
import arrow.core.raise.either
import arrow.core.raise.ensure
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.prototype.next.Outcome
import io.liquidsoftware.workflow.prototype.next.UseCaseSummary
import io.liquidsoftware.workflow.prototype.next.useCase
import io.liquidsoftware.workflow.prototype.next.useCaseConfig
import io.liquidsoftware.workflow.useCase as pipelineUseCase
import io.liquidsoftware.workflow.useCaseConfig as pipelineUseCaseConfig
import io.liquidsoftware.workflow.workflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

// Each proposed improvement as a before and an after that do the same thing. "Before" is the library as it is today.

data class PlaceOrder(val orderId: String, val customerId: String, val items: List<String>, val cardToken: String)
data class Customer(val id: String, val member: Boolean)
data class OrderDto(val orderId: String, val total: Long, val chargeId: String)
data class OrderPaid(val orderId: String) : Event

sealed interface OrderError {
  data object EmptyCart : OrderError
  data object UnknownCustomer : OrderError
  data object OutOfStock : OrderError
}

/** Every service in one fake, which logs what was done to it. */
class Shop(val saveFails: Boolean = false, val paymentHangs: Boolean = false, val paymentCrashes: Boolean = false) {
  val done = java.util.Collections.synchronizedList(mutableListOf<String>())

  context(_: Raise<OrderError>)
  fun customer(id: String): Customer =
    ensureNotNull(mapOf("alice" to Customer("alice", true), "bob" to Customer("bob", false))[id]) { OrderError.UnknownCustomer }

  fun price(items: List<String>): Long = items.size * 1_000L

  context(_: Raise<OrderError>)
  suspend fun reserve(item: String): String {
    delay(1)
    arrow.core.raise.context.ensure(item != "sold-out") { OrderError.OutOfStock }
    done += "reserve $item"
    return item
  }
  fun release(item: String) { done += "release $item" }

  suspend fun charge(cardToken: String, total: Long): String {
    if (paymentHangs) awaitCancellation()
    check(!paymentCrashes) { "gateway rejected $cardToken" }
    done += "charge $total"
    return "ch-$total"
  }
  fun refund(chargeId: String) { done += "refund $chargeId" }
  fun save(orderId: String) { check(!saveFails) { "database is down" }; done += "save $orderId" }
}

object PlainBody {
  data class CustomerOrder(val command: PlaceOrder, val customer: Customer)
  data class PricedOrder(val order: CustomerOrder, val total: Long)
  data class PaidOrder(val priced: PricedOrder, val chargeId: String)

  val memberDiscount = workflow<PricedOrder, PricedOrder, Nothing>("member-discount") { priced ->
    priced.copy(total = priced.total - priced.total / 10)
  }

  fun before(shop: Shop) = pipelineUseCase("PlaceOrder") {
    startWith { command: PlaceOrder ->
      ensure(command.items.isNotEmpty()) { OrderError.EmptyCart }
      command
    }
      .then("load-customer") { command -> CustomerOrder(command, shop.customer(command.customerId)) }
      .then("price-items") { order -> PricedOrder(order, shop.price(order.command.items)) }
      .thenIf(memberDiscount) { priced -> priced.order.customer.member }
      .then("charge-card") { priced -> PaidOrder(priced, shop.charge(priced.order.command.cardToken, priced.total)) }
      .result { paid -> OrderDto(paid.priced.order.command.orderId, paid.priced.total, paid.chargeId) }
  }

  fun after(shop: Shop) = useCase("PlaceOrder") { command: PlaceOrder ->
    ensure(command.items.isNotEmpty()) { OrderError.EmptyCart }
    val customer = step("load-customer") { shop.customer(command.customerId) }
    val price = step("price-items") { shop.price(command.items) }
    val total = if (customer.member) step("member-discount") { price - price / 10 } else price
    val chargeId = step("charge-card") { shop.charge(command.cardToken, total) }
    OrderDto(command.orderId, total, chargeId)
  }
}

object InParallel {
  data class PricedOrder(val command: PlaceOrder, val customer: Customer, val total: Long)

  fun before(shop: Shop): UseCase<PlaceOrder, Failure<OrderError>, Long> {
    val loadCustomer = workflow<PlaceOrder, Customer, OrderError>("load-customer") { shop.customer(it.customerId) }
    val priceItems = workflow<PlaceOrder, Long, Nothing>("price-items") { shop.price(it.items) }

    return pipelineUseCase("PlaceOrder") {
      startWith { command -> command }
        .parallelJoin(loadCustomer, priceItems) { customer, total -> PricedOrder(this, customer, total) }
        .then("reserve-stock") { order ->
          coroutineScope { order.command.items.map { async { shop.reserve(it) } }.awaitAll() }
          order
        }
        .result { order -> order.total }
    }
  }

  fun after(shop: Shop): UseCase<PlaceOrder, Failure<OrderError>, Long> = useCase("PlaceOrder") { command ->
    val (customer, total) = parallel(
      { step("load-customer") { shop.customer(command.customerId) } },
      { step("price-items") { shop.price(command.items) } },
    )
    parallel(command.items) { item -> step("reserve-stock") { shop.reserve(item) } }
    total
  }
}

object Undoing {
  data class Reserved(val command: PlaceOrder, val item: String)
  data class Paid(val reserved: Reserved, val chargeId: String)

  fun before(shop: Shop): UseCase<PlaceOrder, Failure<OrderError>, String> = pipelineUseCase("PlaceOrder") {
    startWith { command -> command }
      .then("reserve-stock") { command -> Reserved(command, shop.reserve(command.items.first())) }
      .then("charge-card") { reserved ->
        try {
          Paid(reserved, shop.charge(reserved.command.cardToken, 1_000))
        } catch (failure: Throwable) {
          withContext(NonCancellable) { shop.release(reserved.item) }
          throw failure
        }
      }
      .then("save-order") { paid ->
        try {
          shop.save(paid.reserved.command.orderId)
        } catch (failure: Throwable) {
          withContext(NonCancellable) {
            shop.refund(paid.chargeId)
            shop.release(paid.reserved.item)
          }
          throw failure
        }
        paid
      }
      .result { paid -> paid.chargeId }
  }

  fun after(shop: Shop): UseCase<PlaceOrder, Failure<OrderError>, String> = useCase("PlaceOrder") { command ->
    step("reserve-stock", undo = { shop.release(it) }) { shop.reserve(command.items.first()) }
    val chargeId = step("charge-card", undo = { shop.refund(it) }) { shop.charge(command.cardToken, 1_000) }
    step("save-order") { shop.save(command.orderId) }
    chargeId
  }
}

/** The opening example for a new README. */
class ReadmeOpening(private val customers: Shop, private val catalog: Shop, private val payments: Shop, private val orders: Shop) {
  context(_: Raise<OrderError>)
  suspend fun before(command: PlaceOrder): OrderDto {
    val customer = customers.customer(command.customerId)
    val total = catalog.price(command.items)
    val chargeId = payments.charge(command.cardToken, total)
    orders.save("${command.orderId} for ${customer.id}")
    return OrderDto(command.orderId, total, chargeId)
  }

  val after = useCase("PlaceOrder") { command: PlaceOrder ->
    val customer = step("load-customer") { customers.customer(command.customerId) }
    val total = step("price-items") { catalog.price(command.items) }
    val chargeId = step("charge-card", undo = { payments.refund(it) }) { payments.charge(command.cardToken, total) }
    step("save-order") { orders.save("${command.orderId} for ${customer.id}") }
    OrderDto(command.orderId, total, chargeId)
  }
}

class ImprovementsTest {
  private val order = PlaceOrder("o-1", "alice", listOf("book", "pen"), "tok-secret")
  private val logger = LoggerFactory.getLogger("io.liquidsoftware.workflow.UseCase") as Logger
  private val logged = ListAppender<ILoggingEvent>()
  private var level: Level? = null

  @BeforeTest fun listen() { level = logger.level; logger.level = Level.DEBUG; logged.start(); logger.addAppender(logged) }
  @AfterTest fun stop() { logger.detachAppender(logged); logger.level = level }

  private fun output(): String {
    val layout = PatternLayout().apply { context = logger.loggerContext; pattern = "%-5level %msg%n%ex{4}"; start() }
    return logged.list.joinToString("") { layout.doLayout(it) }
  }

  @Test
  fun `a plain body gives the same results`() = runTest {
    for (command in listOf(order, order.copy(customerId = "bob"), order.copy(items = emptyList()), order.copy(customerId = "eve"))) {
      assertEquals(PlainBody.before(Shop())(command), PlainBody.after(Shop())(command))
    }
    assertEquals(Either.Right(OrderDto("o-1", 1_800, "ch-1800")), PlainBody.after(Shop())(order))
  }

  @Test
  fun `the README example gives the same results`() = runTest {
    val shop = Shop()
    val example = ReadmeOpening(shop, shop, shop, shop)
    for (command in listOf(order, order.copy(customerId = "eve"))) {
      assertEquals(either<OrderError, OrderDto> { example.before(command) }.mapLeft { Failure.Raised(it) }, example.after(command))
    }
  }

  @Test
  fun `parallel gives the same results`() = runTest {
    for (command in listOf(order, order.copy(customerId = "eve"), order.copy(items = listOf("book", "sold-out")))) {
      assertEquals(InParallel.before(Shop())(command), InParallel.after(Shop())(command))
    }
  }

  @Test
  fun `undo does what the hand-written handlers do`() = runTest {
    val before = Shop(saveFails = true)
    val after = Shop(saveFails = true)
    val _ = Undoing.before(before)(order)
    val _ = Undoing.after(after)(order)
    assertEquals(listOf("reserve book", "charge 1000", "refund ch-1000", "release book"), after.done.toList())
    assertEquals(before.done.toList(), after.done.toList())
  }

  @Test
  fun `a caller that gives up still triggers undo and a summary`() = runTest {
    val beforeSummaries = mutableListOf<Any>()
    val summaries = mutableListOf<UseCaseSummary>()
    val shop = Shop(paymentHangs = true)
    val today = pipelineUseCase<PlaceOrder, OrderError, String>("PlaceOrder", config = pipelineUseCaseConfig { onSummary { beforeSummaries += it } }) {
      startWith { command -> command.cardToken }
        .then("charge-card") { shop.charge(it, 1_000) }
        .result { it }
    }
    assertEquals(null, withTimeoutOrNull(2.seconds) { today(order) })
    println("---- cancelled, before\n${output()}")
    assertEquals(0, beforeSummaries.size)
    logged.list.clear()

    val next = useCase("PlaceOrder", config = useCaseConfig { onSummary { summaries += it } }) { command: PlaceOrder ->
      step("reserve-stock", undo = { shop.release(it) }) { ensure(true) { OrderError.EmptyCart }; shop.reserve(command.items.first()) }
      step("charge-card") { shop.charge(command.cardToken, 1_000) }
    }
    assertEquals(null, withTimeoutOrNull(2.seconds) { next(order) })
    println("---- cancelled, after\n${output()}")
    assertEquals(Outcome.Cancelled, summaries.single().outcome)
    assertEquals("charge-card", summaries.single().stoppedAt)
    assertEquals(listOf("reserve book", "release book"), shop.done.toList())
  }

  @Test
  fun `a crash is logged with its stack trace and without its message`() = runTest {
    val _ = PlainBody.before(Shop(paymentCrashes = true))(order)
    println("---- crash, before\n${output()}")
    logged.list.clear()

    val _ = PlainBody.after(Shop(paymentCrashes = true))(order)
    println("---- crash, after\n${output()}")
    assertContains(output(), "ERROR UseCase crashed name=PlaceOrder step=charge-card")
    assertContains(output(), "Shop.charge(")
    assertFalse("tok-secret" in output())
  }

  @Test
  fun `events are delivered once the use case succeeds`() = runTest {
    val published = mutableListOf<Event>()
    val place = useCase("PlaceOrder", config = useCaseConfig { onEvents { published += it } }) { command: PlaceOrder ->
      step("save-order") {
        ensure(command.items.isNotEmpty()) { OrderError.EmptyCart }
        emit(OrderPaid(command.orderId))
      }
    }
    val _ = place(order.copy(items = emptyList()))
    assertEquals(emptyList(), published)
    val _ = place(order)
    assertEquals(listOf<Event>(OrderPaid("o-1")), published)
  }

  @Test
  fun `a step inside a step keeps its events, its record and its blame`() = runTest {
    val summaries = mutableListOf<UseCaseSummary>()
    val nested = useCase("Nested", config = useCaseConfig { onSummary { summaries += it } }) { fail: Boolean ->
      step("outer") { step("inner") { emit(OrderPaid("o-1")); ensure(!fail) { OrderError.OutOfStock } } }
    }
    val _ = nested(false)
    val _ = nested(true)
    assertEquals(listOf("inner", "outer"), summaries.first().steps.map { it.name })
    assertEquals(1, summaries.first().eventsCount)
    assertEquals("inner", summaries.last().stoppedAt)
  }
}

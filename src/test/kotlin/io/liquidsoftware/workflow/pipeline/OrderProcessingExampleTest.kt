@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.pipeline

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.ensure
import io.liquidsoftware.workflow.BaseEvent
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.UseCaseContext
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

/**
 * The order-processing example from the docs, kept compiling and passing.
 */
class OrderProcessingExampleTest {

  // Input and output
  data class ProcessOrder(val orderId: UUID, val items: List<OrderItem>, val paymentToken: String)
  data class OrderReceipt(val orderId: UUID, val total: Double, val trackingNumber: String)
  data class OrderItem(val sku: String, val quantity: Int, val price: Double)

  // State
  data class OrderDraft(val orderId: UUID, val items: List<OrderItem>, val paymentToken: String)
  data class ValidatedOrder(val orderId: UUID, val items: List<OrderItem>, val paymentToken: String)
  data class Subtotal(val amount: Double)
  data class Tax(val amount: Double)
  data class PricedOrder(
    val order: ValidatedOrder,
    val subtotal: Double,
    val tax: Double,
  ) {
    val total: Double get() = subtotal + tax
  }

  private class InStockOrder(val priced: PricedOrder)
  private class PaidOrder(val orderId: UUID, val total: Double, val itemCount: Int)
  private class Shipment(val paid: PaidOrder, val trackingNumber: String)

  // Events
  data class OrderValidated(val orderId: UUID) : BaseEvent()
  data class PaymentCaptured(val orderId: UUID, val amount: Double) : BaseEvent()
  data class ShipmentPrepared(val orderId: UUID, val trackingNumber: String) : BaseEvent()
  data class ConfirmationSent(val orderId: UUID) : BaseEvent()

  // Errors
  sealed interface OrderError {
    data object EmptyOrder : OrderError
    data object OutOfStock : OrderError
    data class PaymentDeclined(val reason: String) : OrderError
  }

  data class ApiError(val status: Int, val code: String)

  // Steps
  private val validateOrder = workflow<OrderDraft, ValidatedOrder, OrderError>("validate-order") { draft ->
    ensure(draft.items.isNotEmpty()) { OrderError.EmptyOrder }
    emit(OrderValidated(draft.orderId))
    ValidatedOrder(draft.orderId, draft.items, draft.paymentToken)
  }

  private val calculateSubtotal = workflow<ValidatedOrder, Subtotal, Nothing>("calculate-subtotal") { order ->
    Subtotal(order.items.sumOf { it.quantity * it.price })
  }

  private val calculateTax = workflow<ValidatedOrder, Tax, Nothing>("calculate-tax") { order ->
    Tax(order.items.sumOf { it.quantity * it.price } * 0.08)
  }

  // Domain services: plain Kotlin and Arrow, with no dependency on this library.
  private class InventoryService {
    suspend fun isAvailable(order: PricedOrder): Boolean {
      delay(100) // inventory service call
      return order.order.items.none { it.sku == "sold-out" }
    }
  }

  private class PaymentService {
    var attempts = 0

    context(errors: Raise<OrderError>)
    suspend fun capture(confirmed: InStockOrder): PaidOrder {
      attempts++
      delay(150) // payment gateway call
      val order = confirmed.priced.order
      if (order.paymentToken == "declined") errors.raise(OrderError.PaymentDeclined("card declined"))
      return PaidOrder(order.orderId, confirmed.priced.total, order.items.size)
    }
  }

  private class ShippingService {
    var shipments = 0

    suspend fun prepare(paid: PaidOrder): Shipment {
      shipments++
      delay(50) // warehouse service call
      return Shipment(paid, "TRACK-${paid.orderId.toString().take(8)}")
    }
  }

  private val inventory = InventoryService()
  private val payments = PaymentService()
  private val shipping = ShippingService()

  private val checkInventory = workflow<PricedOrder, InStockOrder, OrderError>("check-inventory") { priced ->
    ensure(inventory.isAvailable(priced)) { OrderError.OutOfStock }
    InStockOrder(priced)
  }

  private val capturePayment = workflow<InStockOrder, PaidOrder, OrderError>("capture-payment") { confirmed ->
    val paid = payments.capture(confirmed)
    emit(PaymentCaptured(paid.orderId, paid.total))
    paid
  }

  private val prepareShipment = workflow<PaidOrder, Shipment, Nothing>("prepare-shipment") { paid ->
    val shipment = shipping.prepare(paid)
    emit(ShipmentPrepared(paid.orderId, shipment.trackingNumber))
    shipment
  }

  private val sendConfirmation = workflow<Shipment, Unit, Nothing>("send-confirmation") { shipment ->
    emit(ConfirmationSent(shipment.paid.orderId))
  }

  private fun toApiError(failure: Failure<OrderError>): ApiError =
    when (failure) {
      is Failure.Raised -> when (failure.error) {
        OrderError.EmptyOrder -> ApiError(400, "empty-order")
        OrderError.OutOfStock -> ApiError(409, "out-of-stock")
        is OrderError.PaymentDeclined -> ApiError(402, "payment-declined")
      }
      is Failure.Unexpected -> ApiError(500, "internal")
    }

  // Use case
  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  private val processOrder: UseCase<ProcessOrder, ApiError, OrderReceipt> =
    useCase(name = "ProcessOrder", errors = ::toApiError, config = config) {
      startWith { command -> OrderDraft(command.orderId, command.items, command.paymentToken) }
        .then(validateOrder)
        .parallelJoin(calculateSubtotal, calculateTax) { subtotal, tax ->
          PricedOrder(order = this, subtotal = subtotal.amount, tax = tax.amount) // `this` is the ValidatedOrder
        }
        .then(checkInventory)
        .then(capturePayment)
        .then(prepareShipment)
        .thenLaunch(sendConfirmation)
        .result { shipment -> OrderReceipt(shipment.paid.orderId, shipment.paid.total, shipment.trackingNumber) }
        .logging {
          success { (shipment) -> field("itemCount", shipment.paid.itemCount) }
          failure { failure -> field("unexpected", failure is Failure.Unexpected) }
        }
    }

  private val items = listOf(OrderItem("sku-1", 2, 29.99), OrderItem("sku-2", 1, 49.99))

  @Test
  fun `processes an order end to end`() = runTest {
    val orderId = UUID.randomUUID()

    val context = UseCaseContext.of(UseCaseContext.CORRELATION_ID to "req-101")
    val receipt = assertIs<Either.Right<OrderReceipt>>(processOrder(ProcessOrder(orderId, items, "tok"), context)).value

    assertEquals("TRACK-${orderId.toString().take(8)}", receipt.trackingNumber)
    assertEquals(1, payments.attempts)
    assertEquals(1, shipping.shipments)

    val summary = summaries.single()
    assertEquals("ProcessOrder", summary.useCaseName)
    assertEquals("req-101", summary.correlationId)
    assertTrue(summary.succeeded)
    assertEquals(8, summary.executions.size) // Includes both pricing branches and the join itself.
    assertTrue(summary.executions.all { it.succeeded })
    assertEquals(4, summary.eventsCount)
    assertNull(summary.rootError)
  }

  @Test
  fun `unavailable stock stops checkout before payment`() = runTest {
    val unavailable = listOf(OrderItem("sold-out", 1, 10.00))
    val result = processOrder(ProcessOrder(UUID.randomUUID(), unavailable, "tok"))
    assertEquals(Either.Left(ApiError(409, "out-of-stock")), result)
    assertEquals(0, payments.attempts)
    assertEquals(0, shipping.shipments)
  }

  @Test
  fun `empty orders stop before payment`() = runTest {
    assertEquals(Either.Left(ApiError(400, "empty-order")), processOrder(ProcessOrder(UUID.randomUUID(), emptyList(), "tok")))
    assertEquals(0, payments.attempts)
  }

  @Test
  fun `a declined payment stops checkout before shipment`() = runTest {
    val context = UseCaseContext.of(UseCaseContext.CORRELATION_ID to "req-102")
    val result = processOrder(ProcessOrder(UUID.randomUUID(), items, "declined"), context)
    assertEquals(Either.Left(ApiError(402, "payment-declined")), result)
    assertEquals(1, payments.attempts)
    assertEquals(0, shipping.shipments)

    val summary = summaries.single()
    assertEquals("req-102", summary.correlationId)
    assertFalse(summary.succeeded)
    assertEquals(6, summary.executions.size)
    assertEquals("capture-payment", summary.executions.single { !it.succeeded }.workflowId)
    assertTrue(summary.executions.any { it.workflowId == "check-inventory" && it.succeeded })
    assertTrue(summary.executions.none { it.workflowId == "prepare-shipment" || it.workflowId == "send-confirmation" })
    assertEquals(1, summary.eventsCount)
    assertEquals(
      RootErrorInfo(type = "PaymentDeclined", unexpected = false, message = null, workflowId = "capture-payment"),
      summary.rootError,
    )
  }
}

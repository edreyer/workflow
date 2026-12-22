package io.liquidsoftware.workflow.prototype.checkout

import arrow.core.Either
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.UseCaseConfig
import io.liquidsoftware.workflow.useCase
import io.liquidsoftware.workflow.workflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds

/** The rules in [Checkout]'s file, with the library's pipeline as it is in 0.13.0. */
object TodayPipeline {
  data class PricedCheckout(val command: Checkout, val customer: Customer, val total: Long)
  data class ReservedCheckout(val priced: PricedCheckout, val reservations: List<String>)
  data class PaidCheckout(val reserved: ReservedCheckout, val payment: String)
  data class PlacedCheckout(val customer: Customer, val receipt: Receipt)

  private fun loadCustomer(shop: Shop) =
    workflow<Checkout, Customer, CheckoutError>("load-customer") { command -> shop.customer(command.customerId) }

  private fun priceLines(shop: Shop) =
    workflow<Checkout, Long, Nothing>("price-lines") { command -> shop.price(command.lines) }

  private fun emailReceipt(shop: Shop) =
    workflow<PlacedCheckout, Unit, Nothing>("email-receipt") { placed -> shop.email(placed.customer.email) }

  private fun placeNewOrder(shop: Shop, config: UseCaseConfig): UseCase<Checkout, Failure<CheckoutError>, Receipt> =
    useCase("Checkout", config) {
      startWith { command -> command }
        .parallelJoin(loadCustomer(shop), priceLines(shop)) { customer, total -> PricedCheckout(this, customer, total) }
        .then("reserve-stock") { priced ->
          val reserved = ConcurrentLinkedQueue<String>()
          val reservations = undoOnFailure({ reserved.forEach { shop.release(it) } }) {
            coroutineScope {
              priced.command.lines.map { line -> async { shop.reserve(line).also { reserved += it } } }.awaitAll()
            }
          }
          ReservedCheckout(priced, reservations)
        }
        .then("take-payment") { reserved ->
          val (command, customer, total) = reserved.priced
          val payment = undoOnFailure({ reserved.reservations.forEach { shop.release(it) } }) {
            when (val pay = command.pay) {
              is PayBy.Card -> shop.chargeCard(pay.token, total)
              PayBy.Invoice -> shop.invoice(customer, total)
              is PayBy.GiftCard -> shop.redeem(pay.code, total)
            }
          }
          PaidCheckout(reserved, payment)
        }
        .then("save-order") { paid ->
          val priced = paid.reserved.priced
          val receipt = Receipt(priced.command.orderId, priced.total, paid.payment)
          undoOnFailure({ shop.refund(paid.payment); paid.reserved.reservations.forEach { shop.release(it) } }) {
            shop.save(receipt)
          }
          PlacedCheckout(priced.customer, receipt)
        }
        .thenLaunch(emailReceipt(shop), timeout = 2.seconds)
        .result { placed -> placed.receipt }
    }

  /** Runs [undo] when [block] fails. Raised errors, exceptions and cancellation all arrive as a Throwable here. */
  private suspend inline fun <A> undoOnFailure(crossinline undo: suspend () -> Unit, block: () -> A): A =
    try { block() } catch (failure: Throwable) { withContext(NonCancellable) { undo() }; throw failure }

  // A pipeline can't finish early with a result, so the repeated-order rule sits outside the use case.
  fun checkout(shop: Shop, config: UseCaseConfig): UseCase<Checkout, Failure<CheckoutError>, Receipt> {
    val placeNewOrder = placeNewOrder(shop, config)
    return UseCase { command, context ->
      shop.findReceipt(command.orderId)?.let { Either.Right(it) } ?: placeNewOrder(command, context)
    }
  }
}

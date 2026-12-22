package io.liquidsoftware.workflow.prototype.checkout

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.resilience.saga
import arrow.resilience.transact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** The rules in [Checkout]'s file, with Arrow and coroutines only. No step names, timings or summary. */
object PlainArrow {
  suspend fun checkout(shop: Shop, command: Checkout): Either<CheckoutError, Receipt> = either {
    shop.findReceipt(command.orderId)?.let { return@either it }
    coroutineScope {
      val customerJob = async { shop.customer(command.customerId) }
      val totalJob = async { shop.price(command.lines) }
      val customer = customerJob.await()
      val total = totalJob.await()

      val receipt = saga {
        command.lines.map { line ->
          async { saga({ shop.reserve(line) }) { shop.release(it) } }
        }.awaitAll()
        val payment = saga({ pay(shop, command.pay, customer, total) }) { shop.refund(it) }
        Receipt(command.orderId, total, payment).also { shop.save(it) }
      }.transact()

      launch {
        try { shop.email(customer.email) } catch (ex: CancellationException) { throw ex } catch (ex: Exception) { /* log it */ }
      }
      receipt
    }
  }

  context(_: Raise<CheckoutError>)
  private suspend fun pay(shop: Shop, pay: PayBy, customer: Customer, total: Long): String = when (pay) {
    is PayBy.Card -> shop.chargeCard(pay.token, total)
    PayBy.Invoice -> shop.invoice(customer, total)
    is PayBy.GiftCard -> shop.redeem(pay.code, total)
  }
}

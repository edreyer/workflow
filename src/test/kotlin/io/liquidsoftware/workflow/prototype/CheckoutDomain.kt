package io.liquidsoftware.workflow.prototype.checkout

import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import kotlinx.coroutines.delay

// A checkout with the rules real ones have, written three ways in the files next to this one.
//
//  1. A repeated order returns its original receipt and does nothing else.
//  2. The customer and the price are looked up at the same time.
//  3. Every line is reserved, all at once.
//  4. Payment is by card, invoice or gift card.
//  5. If anything fails after stock is reserved or money is taken, release the stock and refund the money.
//  6. The receipt email goes out in the background and can't fail the order.

data class Checkout(val orderId: String, val customerId: String, val lines: List<Line>, val pay: PayBy)
data class Line(val sku: String, val quantity: Int)
data class Receipt(val orderId: String, val total: Long, val payment: String)
data class Customer(val id: String, val email: String)

sealed interface PayBy {
  data class Card(val token: String) : PayBy
  data object Invoice : PayBy
  data class GiftCard(val code: String) : PayBy
}

sealed interface CheckoutError {
  data object UnknownCustomer : CheckoutError
  data class OutOfStock(val sku: String) : CheckoutError
  data object PaymentDeclined : CheckoutError
}

/** Fake services. [log] is what the outside world saw. */
class Shop(
  private val databaseDown: Boolean = false,
  private val databaseHangs: Boolean = false,
  private val mailDown: Boolean = false,
) {
  val log = mutableListOf<String>()
  private val saved = mutableMapOf<String, Receipt>()

  suspend fun findReceipt(orderId: String): Receipt? {
    delay(1)
    return saved[orderId]
  }

  context(_: Raise<CheckoutError>)
  suspend fun customer(id: String): Customer {
    delay(10)
    ensure(id != "nobody") { CheckoutError.UnknownCustomer }
    return Customer(id, "$id@example.com")
  }

  suspend fun price(lines: List<Line>): Long {
    delay(10)
    return lines.sumOf { it.quantity * 100L }
  }

  context(_: Raise<CheckoutError>)
  suspend fun reserve(line: Line): String {
    if (line.sku == "sold-out") delay(5) // so the other lines are reserved first
    ensure(line.sku != "sold-out") { CheckoutError.OutOfStock(line.sku) }
    log += "reserve ${line.sku}"
    return line.sku
  }

  suspend fun release(reservation: String) {
    delay(1)
    log += "release $reservation"
  }

  context(_: Raise<CheckoutError>)
  suspend fun chargeCard(token: String, amount: Long): String {
    delay(1)
    ensure(token != "declined") { CheckoutError.PaymentDeclined }
    log += "charge $amount"
    return "card-$amount"
  }

  suspend fun invoice(customer: Customer, amount: Long): String {
    delay(1)
    log += "invoice $amount"
    return "invoice-${customer.id}"
  }

  context(_: Raise<CheckoutError>)
  suspend fun redeem(code: String, amount: Long): String {
    delay(1)
    ensure(code != "empty") { CheckoutError.PaymentDeclined }
    log += "redeem $amount"
    return "gift-$code"
  }

  suspend fun refund(payment: String) {
    delay(1)
    log += "refund $payment"
  }

  suspend fun save(receipt: Receipt) {
    delay(if (databaseHangs) 60_000 else 1)
    check(!databaseDown) { "database is down" }
    saved[receipt.orderId] = receipt
    log += "save"
  }

  suspend fun email(to: String) {
    delay(1)
    check(!mailDown) { "mail is down" }
    log += "email $to"
  }
}

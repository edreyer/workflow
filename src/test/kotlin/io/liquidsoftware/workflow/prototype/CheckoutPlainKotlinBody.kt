package io.liquidsoftware.workflow.prototype.checkout

import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.UseCaseConfig
import io.liquidsoftware.workflow.prototype.useCase
import kotlin.time.Duration.Companion.seconds

/** The rules in [Checkout]'s file, with the prototype's plain Kotlin body. */
object PlainKotlinBody {
  fun checkout(shop: Shop, config: UseCaseConfig): UseCase<Checkout, Failure<CheckoutError>, Receipt> =
    useCase("Checkout", config) { command ->
      val earlier = step("find-earlier-order") { shop.findReceipt(command.orderId) }
      if (earlier != null) return@useCase earlier

      val (customer, total) = parallel(
        { step("load-customer") { shop.customer(command.customerId) } },
        { step("price-lines") { shop.price(command.lines) } },
      )
      val _ = parallel(command.lines) { line ->
        step("reserve-stock", undo = { shop.release(it) }) { shop.reserve(line) }
      }
      val payment = step("take-payment", undo = { shop.refund(it) }) {
        when (val pay = command.pay) {
          is PayBy.Card -> shop.chargeCard(pay.token, total)
          PayBy.Invoice -> shop.invoice(customer, total)
          is PayBy.GiftCard -> shop.redeem(pay.code, total)
        }
      }
      val receipt = Receipt(command.orderId, total, payment)
      step("save-order") { shop.save(receipt) }
      launch("email-receipt", timeout = 2.seconds) { shop.email(customer.email) }
      receipt
    }
}

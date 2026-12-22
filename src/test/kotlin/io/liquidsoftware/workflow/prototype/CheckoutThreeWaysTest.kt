package io.liquidsoftware.workflow.prototype.checkout

import arrow.core.Either
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCaseSummary
import io.liquidsoftware.workflow.useCaseConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The same rules, asked of every version. */
abstract class CheckoutContract {
  protected val summaries = mutableListOf<UseCaseSummary>()
  protected val config = useCaseConfig { onSummary { summaries += it } }

  /** Returns the receipt, or the class name of what went wrong. */
  protected abstract suspend fun run(shop: Shop, command: Checkout): Any?

  protected fun order(vararg skus: String, pay: PayBy = PayBy.Card("tok"), customer: String = "ann") =
    Checkout("o-1", customer, skus.map { Line(it, 1) }, pay)

  protected fun Either<Failure<CheckoutError>, Receipt>.receiptOrErrorName(): Any? = fold(
    { failure ->
      when (failure) {
        is Failure.Raised -> failure.error::class.simpleName
        is Failure.Unexpected -> failure.cause::class.simpleName
      }
    },
    { it },
  )

  @Test
  fun `places an order`() = runTest {
    val shop = Shop()
    assertEquals(Receipt("o-1", 200, "card-200"), run(shop, order("a", "b")))
    assertEquals(listOf("reserve a", "reserve b", "charge 200", "save", "email ann@example.com"), shop.log)
  }

  @Test
  fun `takes an invoice or a gift card`() = runTest {
    assertEquals(Receipt("o-1", 100, "invoice-ann"), run(Shop(), order("a", pay = PayBy.Invoice)))
    assertEquals(Receipt("o-1", 100, "gift-g1"), run(Shop(), order("a", pay = PayBy.GiftCard("g1"))))
  }

  @Test
  fun `a repeated order does nothing twice`() = runTest {
    val shop = Shop()
    val first = run(shop, order("a"))
    val seen = shop.log.toList()
    assertEquals(first, run(shop, order("a")))
    assertEquals(seen, shop.log)
  }

  @Test
  fun `an unknown customer reserves nothing`() = runTest {
    val shop = Shop()
    assertEquals("UnknownCustomer", run(shop, order("a", customer = "nobody")))
    assertEquals(emptyList(), shop.log)
  }

  @Test
  fun `a sold-out line releases the others and never charges`() = runTest {
    val shop = Shop()
    assertEquals("OutOfStock", run(shop, order("a", "sold-out")))
    assertEquals(listOf("reserve a", "release a"), shop.log)
  }

  @Test
  fun `a declined payment releases the stock`() = runTest {
    val shop = Shop()
    assertEquals("PaymentDeclined", run(shop, order("a", pay = PayBy.Card("declined"))))
    assertEquals(listOf("reserve a", "release a"), shop.log)
  }

  @Test
  fun `a failed save refunds, then releases`() = runTest {
    val shop = Shop(databaseDown = true)
    assertEquals("IllegalStateException", run(shop, order("a")))
    assertEquals(listOf("reserve a", "charge 100", "refund card-100", "release a"), shop.log)
  }

  @Test
  fun `a caller that gives up during the save still gets the refund`() = runTest {
    val shop = Shop(databaseHangs = true)
    assertNull(withTimeoutOrNull(1_000) { run(shop, order("a")) })
    assertEquals(listOf("reserve a", "charge 100", "refund card-100", "release a"), shop.log)
  }

  @Test
  fun `mail trouble does not fail the order`() = runTest {
    assertEquals(Receipt("o-1", 100, "card-100"), run(Shop(mailDown = true), order("a")))
  }
}

class PlainArrowTest : CheckoutContract() {
  override suspend fun run(shop: Shop, command: Checkout): Any? =
    try {
      PlainArrow.checkout(shop, command).fold({ it::class.simpleName }, { it })
    } catch (ex: CancellationException) {
      throw ex
    } catch (ex: Exception) {
      ex::class.simpleName
    }
}

class TodayPipelineTest : CheckoutContract() {
  override suspend fun run(shop: Shop, command: Checkout): Any? =
    TodayPipeline.checkout(shop, config)(command).receiptOrErrorName()

  @Test
  fun `a repeated order leaves no summary, because that rule sits outside the use case`() = runTest {
    val shop = Shop()
    repeat(2) { val _ = run(shop, order("a")) }
    assertEquals(1, summaries.size)
  }
}

class PlainKotlinBodyTest : CheckoutContract() {
  override suspend fun run(shop: Shop, command: Checkout): Any? =
    PlainKotlinBody.checkout(shop, config)(command).receiptOrErrorName()

  @Test
  fun `a repeated order shows up as a one-step success`() = runTest {
    val shop = Shop()
    repeat(2) { val _ = run(shop, order("a")) }
    assertEquals(listOf("find-earlier-order"), summaries.last().executions.map { it.workflowId })
  }

  @Test
  fun `the summary names the failed step and what was undone`() = runTest {
    val _ = run(Shop(databaseDown = true), order("a"))
    val summary = summaries.single()
    assertEquals("save-order", summary.rootError?.workflowId)
    assertEquals(
      listOf(
        "find-earlier-order", "load-customer", "price-lines", "reserve-stock", "take-payment", "save-order",
        "undo take-payment", "undo reserve-stock",
      ),
      summary.executions.map { it.workflowId },
    )
  }
}

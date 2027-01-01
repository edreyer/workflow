package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.NonEmptyList
import arrow.core.raise.Raise
import arrow.core.raise.context.bind
import arrow.core.raise.context.either
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import arrow.core.raise.context.withError
import arrow.core.raise.context.zipOrAccumulate
import arrow.core.raise.either as arrowEither
import arrow.resilience.Schedule
import arrow.resilience.retry
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.MDC

/** The body of a use case, and steps combined with ordinary Kotlin, coroutines and Arrow. */
class UseCaseTest {
  private sealed interface OrderError {
    data object EmptyOrder : OrderError
    data object SoldOut : OrderError
    data class PaymentFailed(val error: PaymentError) : OrderError
    data class Several(val errors: List<OrderError>) : OrderError
  }

  private data class PaymentError(val attempt: Int)

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }
  private fun stepsOfLastRun() = summaries.last().steps.map { it.name to it.outcome }

  context(_: Raise<OrderError>)
  private fun priceOf(quantity: Int): Int = if (quantity > 0) quantity * 10 else raise(OrderError.EmptyOrder)

  context(_: Raise<OrderError>)
  private suspend fun UseCaseScope.checkQuantity(quantity: Int): Int = step("check-quantity") { priceOf(quantity) / 10 }

  @Test
  fun `the body's value, raised error or exception is the result`() = runTest {
    val run = useCase("PriceOrder") { quantity: Int ->
      check(quantity < 100) { "too many" }
      step("price-items") { priceOf(quantity) }
    }

    assertEquals(Either.Right(20), run(2))
    assertEquals(Either.Left(Failure.Raised(OrderError.EmptyOrder)), run(0))
    assertEquals("too many", assertIs<Failure.Unexpected>(run(100).leftOrNull()).cause.message)
  }

  @Test
  fun `errors maps every failure to what callers see`() = runTest {
    fun status(failure: Failure<OrderError>): Int = when (failure) {
      is Failure.Raised -> 400
      is Failure.Unexpected -> 500
    }
    val run: UseCase<Int, Int, Int> = useCase("PriceOrder", errors = ::status) { quantity ->
      check(quantity < 100)
      priceOf(quantity)
    }

    assertEquals(listOf(Either.Right(20), Either.Left(400), Either.Left(500)), listOf(2, 0, 100).map { run(it) })
  }

  @Test
  fun `loops, early returns and choices are plain Kotlin`() = runTest {
    val run = useCase<_, Nothing, _>("ReadPages") { wanted: Int ->
      if (wanted == 0) return@useCase "nothing to do"
      var pages = 0
      while (step("next-page") { pages < wanted }) pages++
      when {
        pages == 1 -> step("one") { "one" }
        pages < 5 -> step("few") { "few" }
        else -> step("many") { step("count") { "$pages" } }
      }
    }

    assertEquals(listOf("nothing to do", "one", "few", "9"), listOf(0, 1, 3, 9).map { run(it).getOrNull() })
  }

  @Test
  fun `Arrow's recover handles an error raised by a step, also in a reusable function`() = runTest {
    val run = useCase("PriceOrder", config = config) { quantity: Int ->
      val inline = recover({ step("price-items") { priceOf(quantity) } }) { _: OrderError -> 1 }
      val reused = recover({ checkQuantity(quantity) }) { _: OrderError -> 1 }
      ensure(inline + reused < 100) { OrderError.SoldOut }
      inline + reused
    }

    assertEquals(Either.Right(2), run(0))
    assertEquals(listOf("price-items" to Outcome.Failed, "check-quantity" to Outcome.Failed), stepsOfLastRun())
    assertEquals(Either.Left(Failure.Raised(OrderError.SoldOut)), run(50))
  }

  @Test
  fun `recover does not hide an exception`() = runTest {
    val run = useCase<_, Nothing, _>("PriceOrder") { _: Unit ->
      recover({ step("price-items") { error("bug") } }) { _: OrderError -> 1 }
    }

    assertIs<Failure.Unexpected>(run(Unit).leftOrNull())
  }

  @Test
  fun `a recover handler can raise another error`() = runTest {
    val run = useCase("PriceOrder") { quantity: Int ->
      recover({ checkQuantity(quantity) }) { _: OrderError -> raise(OrderError.SoldOut) }
    }

    assertEquals(Either.Left(Failure.Raised(OrderError.SoldOut)), run(0))
  }

  @Test
  fun `Arrow's withError, retry and either work around a step`() = runTest {
    var attempts = 0
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      val charge = withError({ e: PaymentError -> OrderError.PaymentFailed(e) }) {
        retry(Schedule.recurs<PaymentError>(2)) {
          step("charge-card") { attempts++; ensure(attempts > 2) { PaymentError(attempts) }; "ch-$attempts" }
        }
      }
      val points = either { step("load-points") { raise(PaymentError(0)) } }
      charge to points
    }

    assertEquals(Either.Right("ch-3" to Either.Left(PaymentError(0))), run(Unit))
    assertEquals(
      listOf("charge-card" to Outcome.Failed, "charge-card" to Outcome.Failed, "charge-card" to Outcome.Succeeded, "load-points" to Outcome.Failed),
      stepsOfLastRun(),
    )
  }

  @Test
  fun `Arrow's retry and either contain the error of a reusable step`() = runTest {
    val run = useCase<_, OrderError, _>("PriceOrder", config = config) { quantity: Int ->
      val tried = either { checkQuantity(quantity) }
      recover({ retry(Schedule.recurs<OrderError>(2)) { checkQuantity(quantity) } }) { _: OrderError -> tried.getOrNull() ?: -1 }
    }

    assertEquals(Either.Right(-1), run(0))
    assertEquals(List(4) { "check-quantity" to Outcome.Failed }, stepsOfLastRun())
  }

  @Test
  fun `raise and bind go to the nearest handler, also when its error type is the use case's own`() = runTest {
    val soldOut: Either<OrderError, Int> = Either.Left(OrderError.SoldOut)
    fun paymentFailed(@Suppress("unused") error: OrderError): OrderError = OrderError.PaymentFailed(PaymentError(1))
    val raises = useCase<Unit, OrderError, Int>("PlaceOrder") { withError(::paymentFailed) { raise(OrderError.SoldOut) } }
    val binds = useCase<Unit, OrderError, Int>("PlaceOrder") { withError(::paymentFailed) { soldOut.bind() } }
    val bindsInStep = useCase<Unit, OrderError, Int>("PlaceOrder") { withError(::paymentFailed) { step("charge-card") { soldOut.bind() } } }

    val expected = Either.Left(Failure.Raised(OrderError.PaymentFailed(PaymentError(1))))
    assertEquals(listOf(expected, expected, expected), listOf(raises, binds, bindsInStep).map { it(Unit) })
  }

  @Test
  fun `errors can be collected into one error of the use case`() = runTest {
    val emptyOrder: Either<OrderError, Int> = Either.Left(OrderError.EmptyOrder)
    val soldOut: Either<OrderError, Int> = Either.Left(OrderError.SoldOut)
    val run = useCase<Unit, OrderError, Int>("PlaceOrder") {
      withError({ errors: NonEmptyList<OrderError> -> OrderError.Several(errors) }) {
        zipOrAccumulate({ emptyOrder.bind() }, { soldOut.bind() }) { a, b -> a + b }
      }
    }

    assertEquals(Either.Left(Failure.Raised(OrderError.Several(listOf(OrderError.EmptyOrder, OrderError.SoldOut)))), run(Unit))
  }

  @Test
  fun `a step that returns an Either throws, so a forgotten bind shows up on the first run`() = runTest {
    val reserved: Either<OrderError, Int> = Either.Right(1)
    val soldOut: Either<OrderError, Int> = Either.Left(OrderError.SoldOut)
    val forgetful = mapOf<String, UseCase<Either<OrderError, Int>, Failure<OrderError>, String>>(
      "a step" to useCase("Reserve", config = config) { stock -> val _ = step("reserve") { stock }; "done" },
      "with an undo" to useCase("Reserve", config = config) { stock -> step("reserve", undo = { fail("undone") }) { stock }; "done" },
      "in parallel" to useCase("Reserve", config = config) { stock -> parallel(listOf(1, 2)) { step("reserve") { stock } }; "done" },
      "recovered" to useCase("Reserve", config = config) { stock -> recover({ step("reserve") { stock } }) { _: OrderError -> reserved }; "done" },
    )

    forgetful.forEach { (case, run) ->
      listOf(reserved, soldOut).forEach { stock ->
        val failure = assertIs<Failure.Unexpected>(run(stock).leftOrNull(), case)
        assertEquals("Step reserve returned an Either. Call bind() on it inside the step, or handle its error there.", failure.cause.message)
        assertEquals("reserve", summaries.last().stoppedAt)
        assertEquals("StepReturnedEitherException", summaries.last().errorType)
      }
    }
  }

  @Test
  fun `a function that asks for a StepScope can run in every kind of step`() = runTest {
    val calls = mutableListOf<String>()
    class Orders {
      context(_: StepScope, _: Raise<OrderError>)
      suspend fun save(order: String) { ensure(order != "sold-out") { OrderError.SoldOut }; calls += "save $order" }

      context(_: StepScope)
      suspend fun delete(order: String) { calls += "delete $order" }
    }
    val orders = Orders()
    val run = useCase("PlaceOrder") { _: Unit ->
      step("save-order", undo = { orders.delete("plain") }) { orders.save("plain") }
      step("outer") { recover({ step("inner") { orders.save("sold-out") } }) { _: OrderError -> orders.save("nested") } }
      launch("audit") { orders.save("launched") }
      raise(OrderError.EmptyOrder)
    }

    val _ = run(Unit)
    assertEquals(setOf("save plain", "save nested", "save launched", "delete plain"), calls.toSet())
  }

  @Test
  fun `handlers nest in any order, and the nearest one gets the error`() = runTest {
    var attempts = 0
    val soldOut: Either<OrderError, Int> = Either.Left(OrderError.SoldOut)
    fun paymentFailed(@Suppress("unused") error: OrderError): OrderError = OrderError.PaymentFailed(PaymentError(attempts))
    val run = useCase<Unit, OrderError, OrderError>("PlaceOrder") {
      recover({
        retry(Schedule.recurs(2)) {
          attempts++
          withError(::paymentFailed) { arrowEither<OrderError, Int> { ensure(false) { OrderError.EmptyOrder }; 1 }.getOrNull() ?: soldOut.bind() }
        }
        OrderError.EmptyOrder
      }) { error -> error }
    }

    assertEquals(Either.Right(OrderError.PaymentFailed(PaymentError(3))), run(Unit))
  }

  @Test
  fun `a schedule can retry a step on one kind of exception`() = runTest {
    var attempts = 0
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      Schedule.recurs<IOException>(2).retry { step("charge-card") { if (++attempts < 3) throw IOException("reset") else attempts } }
    }

    assertEquals(Either.Right(3), run(Unit))
    assertEquals(listOf(Outcome.Crashed, Outcome.Crashed, Outcome.Succeeded), stepsOfLastRun().map { it.second })
  }

  @Test
  fun `steps can run in the caller's own coroutines on many threads`() = runTest {
    val run = useCase("ReserveAll", config = config) { count: Int ->
      coroutineScope {
        launch { step("reserve-gift") { } }
        withContext(Dispatchers.Default) {
          (1..count).map { i -> async { step("reserve") { delay(1); ensure(i != 500) { OrderError.SoldOut }; i } } }.awaitAll()
        }
      }.sum()
    }

    assertEquals(Either.Right(499 * 500 / 2), run(499))
    assertEquals(500, summaries.last().steps.size)
    assertEquals(Either.Left(Failure.Raised(OrderError.SoldOut)), run(500))
    assertEquals("reserve", summaries.last().stoppedAt)
  }

  @Test
  fun `a step can emit to a flow around the use case`() = runTest {
    val progress = flow {
      val run = useCase<_, Nothing, _>("PlaceOrder") { _: Unit -> step("price-items") { step("price-item") { this@flow.emit("half") } } }
      emit(run(Unit).isRight())
    }

    assertEquals(listOf("half", true), progress.toList())
  }

  @Test
  fun `a time limit in the body is an exception, or a null to handle`() = runTest {
    val run = useCase<_, Nothing, _>("LoadPrice", config = config) { _: Unit ->
      val fallback = withTimeoutOrNull(10.milliseconds) { step("ask-supplier") { awaitCancellation() } } ?: 5
      step("ask-warehouse") { withTimeout(1.seconds) { awaitCancellation() } }
      fallback
    }

    assertIs<TimeoutCancellationException>(assertIs<Failure.Unexpected>(run(Unit).leftOrNull()).cause)
    assertEquals(listOf("ask-supplier" to Outcome.Cancelled, "ask-warehouse" to Outcome.Crashed), stepsOfLastRun())
  }

  @Test
  fun `a use case can call another one`() = runTest {
    val price = useCase("PriceOrder", errors = { _: Failure<OrderError> -> OrderError.EmptyOrder }) { quantity: Int -> priceOf(quantity) }
    val run = useCase("PlaceOrder", config = config) { quantity: Int -> step("price-order") { price(quantity).bind() } + 1 }

    assertEquals(Either.Right(21), run(2))
    assertEquals(Either.Left(Failure.Raised(OrderError.EmptyOrder)), run(0))
    assertEquals("price-order", summaries.last().stoppedAt)
  }

  @Test
  fun `the correlation ID is in the MDC until the caller has its result`() = runTest {
    val seen = mutableListOf<String?>()
    @IgnorableReturnValue
    fun look() = MDC.get("correlationId").also { seen += it }
    val config = useCaseConfig { onSummary { look() }; onEvents { look() } }
    val run = useCase("PriceOrder", errors = { _: Failure<OrderError> -> look() }, config = config) { quantity: Int ->
      look()
      undoOnFailure { step("price-items") { withContext(Dispatchers.Default) { look(); emit(object : Event {}); priceOf(quantity) } } }
      context[UseCaseContext.CORRELATION_ID]
    }
    val request = UseCaseContext.of(UseCaseContext.CORRELATION_ID to "req-1")

    assertEquals(Either.Right("req-1"), run(1, request))
    assertEquals(Either.Left("req-1"), run(0, request))
    assertEquals(List<String?>(8) { "req-1" }, seen)
    assertEquals(null, MDC.get("correlationId"))
    assertEquals(Either.Right(null), run(1))
  }

  @Test
  fun `a caller can be tested with a lambda`() = runTest {
    val fake = UseCase<Int, String, Int> { input, _ -> Either.Right(input + 1) }

    assertEquals(Either.Right(2), fake(1))
  }
}

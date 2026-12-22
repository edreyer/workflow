package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.context.bind
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import arrow.core.raise.context.withError
import arrow.resilience.Schedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalCoroutinesApi::class) // currentTime
class UndoTest {
  private enum class OrderError { SoldOut, RefundRefused }
  private enum class Ending { Succeed, Raise, Crash, Hang }

  private val done = mutableListOf<String>()
  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  private val placeOrder = useCase("PlaceOrder", config = config) { ending: Ending ->
    step("reserve-stock", undo = { delay(10); done += "release $it" }) { done += "reserve"; "r-1" }
    step("charge-card", undo = { delay(10); done += "refund $it" }) { done += "charge"; "ch-1" }
    step("save-order", undo = { done += "never: this step failed" }) {
      when (ending) {
        Ending.Succeed -> done.add("save")
        Ending.Raise -> raise(OrderError.SoldOut)
        Ending.Crash -> error("database is down")
        Ending.Hang -> awaitCancellation()
      }
    }
  }

  @Test
  fun `nothing is undone after success`() = runTest {
    assertEquals(Either.Right(true), placeOrder(Ending.Succeed))
    assertEquals(listOf("reserve", "charge", "save"), done)
  }

  @Test
  fun `finished steps are undone in reverse order, however the use case ends`() = runTest {
    for ((ending, outcome) in listOf(Ending.Raise to Outcome.Failed, Ending.Crash to Outcome.Crashed, Ending.Hang to Outcome.Cancelled)) {
      done.clear()
      val _ = withTimeoutOrNull(1.seconds) { placeOrder(ending) }

      assertEquals(listOf("reserve", "charge", "refund ch-1", "release r-1"), done, "$ending")
      assertEquals(outcome, summaries.last().outcome)
      assertEquals("save-order", summaries.last().stoppedAt)
      assertEquals(
        listOf("undo charge-card" to Outcome.Succeeded, "undo reserve-stock" to Outcome.Succeeded),
        summaries.last().steps.takeLast(2).map { it.name to it.outcome },
      )
    }
  }

  @Test
  fun `a step that finishes although the caller gave up is undone`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      step("charge-card", undo = { done += "refund $it" }) { withContext(NonCancellable) { delay(2.seconds) }; "ch-1" }
    }

    assertEquals(null, withTimeoutOrNull(1.seconds) { run(Unit) })
    assertEquals(listOf("refund ch-1"), done)
  }

  @Test
  fun `an undo that fails does not stop the others or change the result`() = runTest {
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      step("one", undo = { done += "one" }) { }
      step("two", undo = { error("bug") }) { }
      step("three", undo = { raise(OrderError.RefundRefused) }) { }
      step("four", undo = { done += "four" }) { }
      ensure(false) { OrderError.SoldOut }
    }

    assertEquals(Either.Left(Failure.Raised(OrderError.SoldOut)), run(Unit))
    assertEquals(listOf("four", "one"), done)
    assertEquals(null, summaries.single().stoppedAt)
    assertEquals(
      listOf(Outcome.Succeeded, Outcome.Failed, Outcome.Crashed, Outcome.Succeeded),
      summaries.single().steps.takeLast(4).map { it.outcome },
    )
  }

  @Test
  fun `an undo's error is in the summary, also when the handler around its step is gone`() = runTest {
    val refused: Either<OrderError, Unit> = Either.Left(OrderError.RefundRefused)
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      withError({ _: String -> OrderError.SoldOut }) {
        step("raises", undo = { raise("card expired") }) { }
        step("binds", undo = { refused.bind() }) { }
        step("forgets-bind", undo = { refused }) { }
      }
      raise(OrderError.SoldOut)
    }

    assertEquals(Either.Left(Failure.Raised(OrderError.SoldOut)), run(Unit))
    assertEquals(
      mapOf(
        "undo forgets-bind" to Failure.Raised(OrderError.RefundRefused),
        "undo binds" to Failure.Raised(OrderError.RefundRefused),
        "undo raises" to Failure.Raised("card expired"),
      ),
      summaries.single().steps.takeLast(3).associate { it.name to it.failure },
    )
  }

  @Test
  fun `a step that returns a Left failed, so it isn't undone`() = runTest {
    val soldOut: Either<OrderError, Int> = Either.Left(OrderError.SoldOut)
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      step("charge-card", undo = { done += "never" }) { soldOut }
      raise(OrderError.RefundRefused)
    }

    val _ = run(Unit)
    assertEquals(emptyList(), done)
    assertEquals(listOf("charge-card" to Outcome.Failed), summaries.single().steps.map { it.name to it.outcome })
    assertEquals(Failure.Raised(OrderError.SoldOut), summaries.single().steps.single().failure)
  }

  @Test
  fun `a recovered failure undoes nothing until the use case itself fails`() = runTest {
    val run = useCase("PlaceOrder") { ok: Boolean ->
      recover({ step("reserve", undo = { done += "release" }) { }; raise(OrderError.SoldOut) }) { _: OrderError -> done += "handled" }
      ensure(ok) { OrderError.SoldOut }
    }

    val _ = run(true)
    assertEquals(listOf("handled"), done)
    done.clear()
    val _ = run(false)
    assertEquals(listOf("handled", "release"), done)
  }

  @Test
  fun `undoOnFailure undoes the steps of an attempt before the fallback runs`() = runTest {
    val run = useCase<_, OrderError, _>("PlaceOrder", config = config) { problem: String ->
      step("find-order", undo = { done += "forget order" }) { }
      recover({
        undoOnFailure {
          parallel(listOf("a", "b")) { item -> step("reserve", undo = { done += "release $it" }) { item } }
          step("outer") { step("hold", undo = { done += "drop hold" }) { } }
          when (problem) {
            "raise" -> raise(OrderError.SoldOut)
            "left" -> Either.Left(OrderError.SoldOut)
            else -> done += "attempt worked"
          }
        }
      }) { _: OrderError -> done += "fallback" }
      ensure(problem != "later") { OrderError.SoldOut }
    }

    val _ = run("raise")
    assertEquals(listOf("drop hold", "release b", "release a", "fallback"), done)
    assertEquals(Outcome.Succeeded, summaries.last().outcome)
    done.clear()
    val _ = run("left")
    assertEquals(listOf("drop hold", "release b", "release a"), done)
    done.clear()
    val _ = run("none")
    assertEquals(listOf("attempt worked"), done)
    done.clear()
    val _ = run("later")
    assertEquals(listOf("attempt worked", "drop hold", "release b", "release a", "forget order"), done)
  }

  @Test
  fun `undoOnFailure cleans up between attempts, after exceptions and for a caller that gives up`() = runTest {
    var attempts = 0
    val run = useCase<_, OrderError, _>("PlaceOrder", config = config) { problem: String ->
      retry(Schedule.recurs<OrderError>(1)) {
        attempts++
        undoOnFailure {
          step("reserve", undo = { delay(10); done += "release $it" }) { attempts }
          when (problem) {
            "raise" -> raise(OrderError.SoldOut)
            "throw" -> error("bug")
            else -> awaitCancellation()
          }
        }
      }
    }

    assertEquals(Either.Left(Failure.Raised(OrderError.SoldOut)), run("raise"))
    assertEquals(listOf("release 1", "release 2"), done)
    done.clear()
    assertIs<Failure.Unexpected>(run("throw").leftOrNull())
    assertEquals(listOf("release 3"), done)
    done.clear()
    assertEquals(null, withTimeoutOrNull(1.seconds) { run("hang") })
    assertEquals(listOf("release 4"), done)
  }

  @Test
  fun `undoOnFailure can be nested and used at the same time`() = runTest {
    val run = useCase<_, OrderError, _>("PlaceOrder", config = config) { _: Unit ->
      undoOnFailure {
        step("one", undo = { done += "undo one" }) { }
        parallel(listOf("a", "b")) { item ->
          recover({
            undoOnFailure {
              step("reserve", undo = { done += "release $it" }) { item }
              delay(10)
              ensure(item != "a") { OrderError.SoldOut }
            }
          }) { _: OrderError -> done += "without $item" }
        }
        raise(OrderError.SoldOut)
      }
    }

    val _ = run(Unit)
    assertEquals(listOf("release a", "without a", "release b", "undo one"), done)
  }

  @Test
  fun `the last step is undone first, also when it ran next to an undoOnFailure block`() = runTest {
    val run = useCase<_, OrderError, _>("PlaceOrder", config = config) { _: Unit ->
      val _ = parallel(
        { undoOnFailure { step("first", undo = { done += "undo first" }) { }; delay(20) } },
        { delay(10); step("second", undo = { done += "undo second" }) { } },
      )
      raise(OrderError.SoldOut)
    }

    val _ = run(Unit)
    assertEquals(listOf("undo second", "undo first"), done)
  }

  @Test
  fun `an undo that hangs is stopped at the config's time limit, and the others still run`() = runTest {
    val run = useCase<_, OrderError, _>("PlaceOrder", config = useCaseConfig(config) { undoTimeout(5.seconds) }) { _: Unit ->
      step("reserve-stock", undo = { delay(4.seconds); done += "release" }) { }
      step("charge-card", undo = { awaitCancellation() }) { }
      awaitCancellation()
    }

    assertEquals(null, withTimeoutOrNull(1.seconds) { run(Unit) })
    assertEquals(10_000, currentTime)
    assertEquals(listOf("release"), done)
    assertEquals(null, summaries.single().stoppedAt)
    assertEquals(
      listOf("undo charge-card" to Outcome.Cancelled, "undo reserve-stock" to Outcome.Succeeded),
      summaries.single().steps.takeLast(2).map { it.name to it.outcome },
    )
    val _ = assertFailsWith<IllegalArgumentException> { useCaseConfig { undoTimeout(Duration.ZERO) } }
  }

  @Test
  fun `parallel steps that finished are undone when another fails`() = runTest {
    val run = useCase("PlaceOrder") { items: List<Int> ->
      parallel(items) { item -> step("reserve", undo = { done += "release $it" }) { delay(item.toLong()); ensure(item != 2) { OrderError.SoldOut }; item } }
    }

    assertEquals(Failure.Raised(OrderError.SoldOut), run(listOf(1, 2, 3)).leftOrNull())
    assertEquals(listOf("release 3", "release 1"), done)
  }

  @Test
  fun `a caller that gives up while launched work runs still triggers undo`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      step("charge-card", undo = { done += "refund" }) { }
      launch("email") { awaitCancellation() }
    }

    assertEquals(null, withTimeoutOrNull(1.seconds) { run(Unit) })
    assertEquals(listOf("refund"), done)
    assertEquals(Outcome.Cancelled, summaries.single().outcome)
  }

  @Test
  fun `undo does not wait for launched work`() = runTest {
    val run = useCase("PlaceOrder") { _: Unit ->
      launch("email") { delay(10); done += "email" }
      step("charge-card", undo = { done += "refund" }) { }
      raise(OrderError.SoldOut)
    }

    assertIs<Failure.Raised<OrderError>>(run(Unit).leftOrNull())
    assertEquals(listOf("refund", "email"), done)
  }

  @Test
  fun `a step that finishes in launched work after the failure is undone too`() = runTest {
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      launch("reserve-gift") { step("gift", undo = { done += "release gift" }) { delay(10) } }
      ensure(false) { OrderError.SoldOut }
    }

    assertIs<Failure.Raised<OrderError>>(run(Unit).leftOrNull())
    assertEquals(listOf("release gift"), done)
  }
}

package io.liquidsoftware.workflow.prototype.next

import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.withError
import arrow.resilience.Schedule
import arrow.resilience.retry
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.ParallelErrorPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Steps used with ordinary Kotlin, coroutines and Arrow, in the combinations a pipeline needed combinators for. */
class CompositionTest {
  private sealed interface Err {
    data object A : Err
    data object B : Err
    data class Wrapped(val inner: Inner) : Err
  }
  private data class Inner(val n: Int)

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  private suspend fun UseCaseScope<Err>.check(n: Int): Int = step("check") { ensure(n > 0) { Err.A }; n }

  @Test
  fun `recover handles a failed step, also one in a reusable function`() = runTest {
    val run = useCase("Recover", config = config) { n: Int ->
      val inline = recover({ step("inline") { ensure(n > 0) { Err.A }; n } }) { _: Err -> 10 }
      val reused = recover({ check(n) }) { _ -> 10 }
      ensure(inline + reused < 100) { Err.B }
      inline + reused
    }
    assertEquals(Either.Right(20), run(0))
    assertEquals(listOf("inline" to Outcome.Failed, "check" to Outcome.Failed), summaries.last().steps.map { it.name to it.outcome })
    assertEquals(null, summaries.last().stoppedAt)
    assertEquals(Either.Left(Failure.Raised(Err.B)), run(99))
    assertEquals(null, summaries.last().stoppedAt) // the check failed outside any step, after two that succeeded
  }

  @Test
  fun `withError, retry and either work around a step`() = runTest {
    var attempts = 0
    val run = useCase("Around", config = config) { n: Int ->
      ensure(n >= 0) { Err.A }
      val retried = withError({ e: Inner -> Err.Wrapped(e) }) {
        retry(Schedule.recurs<Inner>(2)) { step("retried") { attempts++; ensure(attempts > 2) { Inner(attempts) }; attempts } }
      }
      val kept = either { step("kept") { ensure(n > 0) { Inner(n) }; n } }
      retried to kept
    }
    assertEquals(Either.Right(3 to Either.Left(Inner(0))), run(0))
    assertEquals(listOf(Outcome.Failed, Outcome.Failed, Outcome.Succeeded), summaries.single().steps.filter { it.name == "retried" }.map { it.outcome })
  }

  @Test
  fun `the caller's own async is safe`() = runTest {
    val run = useCase("Async", config = config) { n: Int ->
      ensure(n > 0) { Err.A }
      coroutineScope {
        withContext(Dispatchers.Default) { (1..n).map { i -> async { step("work") { delay(1); ensure(i != 500) { Err.B }; i } } }.awaitAll() }
      }.sum()
    }
    assertEquals(Either.Right(499 * 500 / 2), run(499))
    assertEquals(499, summaries.last().steps.size)
    assertEquals(Either.Left(Failure.Raised(Err.B)), run(500))
    assertEquals("work", summaries.last().stoppedAt)
  }

  @Test
  fun `parallel reports the first error in written order, or stops early`() = runTest {
    val both = useCase("Both", config = config) { policy: ParallelErrorPolicy ->
      parallel(
        { step("slow") { delay(50); ensure(false) { Err.A } } },
        { step("fast") { ensure(false) { Err.B } } },
        policy = policy,
      )
    }
    assertEquals(Either.Left(Failure.Raised(Err.A)), both(ParallelErrorPolicy.WaitAll).map { })
    assertEquals("slow", summaries.last().stoppedAt)
    assertEquals(Either.Left(Failure.Raised(Err.B)), both(ParallelErrorPolicy.FailFast).map { })
    assertEquals("fast", summaries.last().stoppedAt)
    assertEquals(mapOf("fast" to Outcome.Failed, "slow" to Outcome.Cancelled), summaries.last().steps.associate { it.name to it.outcome })
  }

  @Test
  fun `launched work outlives a failure and never changes the outcome`() = runTest {
    val sent = CompletableDeferred<Unit>()
    val run = useCase("Launch", config = config) { n: Int ->
      launch("raises") { delay(5); ensure(false) { Err.B } }
      launch("throws") { delay(5); error("boom") }
      launch("hangs", timeout = 1.seconds) { awaitCancellation() }
      launch("works") { delay(20); sent.complete(Unit) }
      ensure(n > 0) { Err.A }
      n
    }
    assertEquals(Either.Right(1), run(1))
    assertEquals(listOf("raises", "throws", "hangs"), summaries.last().launchedFailures)
    assertEquals(Either.Left(Failure.Raised(Err.A)), run(0))
    assertEquals(4, summaries.last().steps.size)
    assertEquals(true, sent.isCompleted)
  }

  @Test
  fun `a timeout in the body is a crash, and one failed undo doesn't stop the others`() = runTest {
    val undone = mutableListOf<String>()
    val run = useCase("Undo", config = config) { n: Int ->
      ensure(n > 0) { Err.A }
      step("one", undo = { undone += "one" }) { }
      step("two", undo = { error("boom") }) { }
      step("three", undo = { undone += "three" }) { }
      step("four") { withTimeout(10.milliseconds) { awaitCancellation() } }
    }
    assertIs<Failure.Unexpected>(run(1).leftOrNull())
    assertEquals(listOf("three", "one"), undone)
    assertEquals("four", summaries.single().stoppedAt)
  }

  @Test
  fun `a loop, an early return and a choice of three are plain Kotlin`() = runTest {
    val run = useCase("Plain", config = config) { n: Int ->
      ensure(n >= 0) { Err.A }
      if (n == 0) return@useCase "nothing to do"
      var pages = 0
      while (step("next-page") { pages < n }) pages++
      when {
        pages == 1 -> step("one") { "one" }
        pages < 5 -> step("few") { "few" }
        else -> step("many") { step("count") { "$pages" } }
      }
    }
    assertEquals(listOf("nothing to do", "one", "few", "9"), listOf(0, 1, 3, 9).map { run(it).getOrNull() })
  }
}

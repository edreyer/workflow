package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.context.ensure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class) // currentTime
class ParallelTest {
  private enum class StockError { SoldOut, Discontinued }

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }
  private fun outcomes() = summaries.last().steps.associate { it.name to it.outcome }

  @Test
  fun `two or three blocks run at once and keep their types`() = runTest {
    val run = useCase<_, Nothing, _>("Load") { _: Unit ->
      val (name, age) = parallel({ step("name") { delay(100); "alice" } }, { step("age") { delay(100); 42 } })
      val (a, b, c) = parallel({ delay(100); 1 }, { delay(100); "two" }, { delay(100); 3.0 })
      "$name $age $a $b $c"
    }

    assertEquals(Either.Right("alice 42 1 two 3.0"), run(Unit))
    assertEquals(200, currentTime)
  }

  @Test
  fun `a list runs at once and keeps its order`() = runTest {
    val run = useCase<_, Nothing, _>("Load", config = config) { items: List<Int> ->
      parallel(items) { item -> step("load") { delay(100L - item); item * 2 } }
    }

    assertEquals(Either.Right(listOf(2, 4, 6)), run(listOf(1, 2, 3)))
    assertEquals(99, currentTime)
    assertEquals(3, summaries.last().steps.size)
    assertEquals(Either.Right(emptyList()), run(emptyList()))
  }

  @Test
  fun `a list runs no more items at once than concurrency allows`() = runTest {
    var running = 0
    var most = 0
    val run = useCase<_, Nothing, _>("Load") { concurrency: Int ->
      parallel((1..10).toList(), concurrency) { item ->
        most = maxOf(most, ++running)
        delay(100)
        running--
        item
      }
    }

    assertEquals(Either.Right((1..10).toList()), run(4))
    assertEquals(4, most)
    assertEquals(300, currentTime)
    assertIs<IllegalArgumentException>(assertIs<Failure.Unexpected>(run(0).leftOrNull()).cause)
  }

  @Test
  fun `FailFast doesn't start the items that wait their turn`() = runTest {
    val run = useCase("Reserve", config = config) { _: Unit ->
      parallel(listOf(1, 2, 3), concurrency = 1, policy = ParallelErrorPolicy.FailFast) { item ->
        step("item-$item") { delay(10); ensure(item != 1) { StockError.SoldOut } }
      }
    }

    assertEquals(Failure.Raised(StockError.SoldOut), run(Unit).leftOrNull())
    assertEquals(mapOf("item-1" to Outcome.Failed), outcomes())
  }

  private fun twoFailures(policy: ParallelErrorPolicy) = useCase("Reserve", config = config) { _: Unit ->
    parallel(
      { step("slow") { delay(50); ensure(false) { StockError.SoldOut } } },
      { step("fast") { ensure(false) { StockError.Discontinued } } },
      policy = policy,
    )
  }

  @Test
  fun `WaitAll lets everything finish and reports the first error as written`() = runTest {
    assertEquals(Failure.Raised(StockError.SoldOut), twoFailures(ParallelErrorPolicy.WaitAll)(Unit).leftOrNull())
    assertEquals(mapOf("fast" to Outcome.Failed, "slow" to Outcome.Failed), outcomes())
    assertEquals("slow", summaries.last().stoppedAt)
  }

  @Test
  fun `FailFast cancels the rest`() = runTest {
    assertEquals(Failure.Raised(StockError.Discontinued), twoFailures(ParallelErrorPolicy.FailFast)(Unit).leftOrNull())
    assertEquals(mapOf("fast" to Outcome.Failed, "slow" to Outcome.Cancelled), outcomes())
    assertEquals("fast", summaries.last().stoppedAt)
    assertEquals(0, currentTime)
  }

  @Test
  fun `FailFast returns every result when nothing fails`() = runTest {
    val run = useCase<_, Nothing, _>("Load") { _: Unit ->
      parallel(listOf(1, 2), policy = ParallelErrorPolicy.FailFast) { delay(10); it }
    }

    assertEquals(Either.Right(listOf(1, 2)), run(Unit))
  }

  @Test
  fun `an exception in one block does not cancel the others under WaitAll`() = runTest {
    val run = useCase<_, Nothing, _>("Load", config = config) { _: Unit ->
      parallel({ step("crashes") { error("bug") } }, { step("finishes") { delay(50) } })
    }

    assertIs<Failure.Unexpected>(run(Unit).leftOrNull())
    assertEquals(mapOf("crashes" to Outcome.Crashed, "finishes" to Outcome.Succeeded), outcomes())
    assertEquals("crashes", summaries.last().stoppedAt)
  }

  @Test
  fun `a block that cancels itself is a crash, not a missing result`() = runTest {
    for (policy in ParallelErrorPolicy.entries) {
      val run = useCase<_, Nothing, _>("Load", config = config) { items: List<Int> ->
        parallel(items, policy = policy) { item -> if (item == 2) currentCoroutineContext().cancel(); delay(1); item }
      }

      assertIs<Failure.Unexpected>(run(listOf(1, 2, 3)).leftOrNull(), "$policy")
      assertEquals(Outcome.Crashed, summaries.last().outcome)
    }
  }

  @Test
  fun `parallel work can be nested`() = runTest {
    val run = useCase("Reserve", config = config) { _: Unit ->
      parallel(
        { parallel(listOf(1, 2, 3)) { item -> step("item-$item") { delay(10); ensure(item != 2) { StockError.SoldOut } } } },
        { step("other") { awaitCancellation() } },
        policy = ParallelErrorPolicy.FailFast,
      )
    }

    assertEquals(Failure.Raised(StockError.SoldOut), run(Unit).leftOrNull())
    assertEquals("item-2", summaries.last().stoppedAt)
    assertEquals(Outcome.Cancelled, outcomes()["other"])
  }
}

@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.pipeline

import arrow.core.Either
import arrow.resilience.Schedule
import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.ParallelErrorPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

class ParallelJoinSummaryTest {
  private object Quoted : Event
  private object Attempted : Event

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }
  private val quote = workflow<Int, Int, Nothing>("quote") { emit(Quoted); it }
  private val charge = workflow<Int, Int, String>("charge") {
    delay(10) // The quote finishes first, even with FailFast.
    // Two events distinguish the failed branch from the successful branch in the count.
    emit(Attempted)
    emit(Attempted)
    raise("declined")
  }
  private val checkout = parallelJoin(charge, quote) { paid, _ -> paid }

  private suspend fun failureSummary(
    error: String = "declined",
    build: (Pipeline<Int, String, Int>) -> Pipeline<Int, String, Int>,
  ): UseCaseSummary {
    val pay = useCase<Int, String, Int>("Pay", config = config) {
      build(startWith { it }).result { it }
    }

    assertEquals(Either.Left(Failure.Raised(error)), pay(1))
    val summary = summaries.single()
    assertEquals("charge", summary.rootError?.workflowId)
    return summary
  }

  @Test
  fun `a reusable join counts only the successful branch on failure`() = runTest {
    assertEquals(1, failureSummary { it.then(checkout) }.eventsCount)
  }

  @Test
  fun `mapping a fail-fast join keeps the completed branch and the failure source`() = runTest {
    val fast = parallelJoin(charge, quote, policy = ParallelErrorPolicy.FailFast) { paid, _ -> paid }
    val summary = failureSummary("payment-declined") { it.then(fast.mapError { reason -> "payment-$reason" }) }

    assertEquals(1, summary.eventsCount)
  }

  @Test
  fun `thenIf keeps successful join branches`() = runTest {
    assertEquals(1, failureSummary { it.thenIf(checkout) { true } }.eventsCount)
  }

  @Test
  fun `branch keeps successful join branches`() = runTest {
    assertEquals(1, failureSummary { it.branch(quote, checkout) { false } }.eventsCount)
  }

  @Test
  fun `a failed ordinary step still discards its own events`() = runTest {
    assertEquals(0, failureSummary { it.then(charge) }.eventsCount)
  }

  @Test
  fun `a successful reusable join merges events once in parameter order`() = runTest {
    val slow = workflow<Int, Int, Nothing>("slow") { delay(10); emit(Attempted); it }
    val joined = parallelJoin(slow, quote) { paid, _ -> paid }
    val pay = useCase<Int, Nothing, List<Event>>("Pay", config = config) {
      startWith { it }.then(joined).result { events }
    }

    assertEquals(Either.Right(listOf<Event>(Attempted, Quoted)), pay(1))
    assertEquals(2, summaries.single().eventsCount)
  }

  @Test
  fun `retrying the whole join keeps only the winning attempt in branch order`() = runTest {
    var attempts = 0
    val flaky = workflow<Int, Int, String>("charge") {
      delay(10)
      emit(Attempted)
      if (++attempts == 1) raise("busy")
      it
    }
    val retried = parallelJoin(flaky, quote) { paid, _ -> paid }.retry(Schedule.recurs(1))
    val pay = useCase<Int, String, List<Event>>("Pay", config = config) {
      startWith { it }.then(retried).result { events }
    }

    assertEquals(Either.Right(listOf<Event>(Attempted, Quoted)), pay(1))
    assertEquals(2, attempts)
    assertEquals(2, summaries.single().eventsCount)
  }

  @Test
  fun `recovering the whole join discards the failed run's events`() = runTest {
    val recovered = checkout.recover<Int, Int, String, Nothing> { _, _ -> 0 }
    val pay = useCase<Int, Nothing, List<Event>>("Pay", config = config) {
      startWith { it }.then(recovered).result { events }
    }

    assertEquals(Either.Right(emptyList()), pay(1))
    assertEquals(0, summaries.single().eventsCount)
  }
}

@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.pipeline

import arrow.core.Either
import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class ThenLaunchIsolationTest {
  private object Audited : Event

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }
  private val cancelled = workflow<Int, Unit, Nothing>("mail") {
    currentCoroutineContext().cancel(CancellationException("private data"))
    awaitCancellation()
  }

  @Test
  fun `a launch cancelling itself preserves the main result`() = runTest {
    val run = useCase<Int, Nothing, Int>("Save", config = config) {
      startWith { it }.thenLaunch(cancelled, timeout = 1.seconds).result { it }
    }

    assertEquals(Either.Right(1), run(1))
    val summary = summaries.single()
    assertTrue(summary.succeeded)
    assertEquals("thenLaunch failure mail (An exception occurred)", summary.launchedFailures.single())
    assertFalse(summary.executions.single { it.workflowId == "mail" }.succeeded)
  }

  @Test
  fun `a launch cancelling itself cannot mask a later rejection`() = runTest {
    val run = useCase<Int, String, Int>("Save", config = config) {
      startWith { it }
        .thenLaunch(cancelled)
        .then<Int>("save") { raise("declined") }
        .result { it }
    }

    assertEquals(Either.Left(Failure.Raised("declined")), run(1))
    val summary = summaries.single()
    assertEquals("save", summary.rootError?.workflowId)
    assertTrue(summary.launchedFailures.single().contains("mail"))
  }

  @Test
  fun `awaitLaunched merges sibling events and a redacted cancellation failure`() = runTest {
    val audit = workflow<Int, Unit, Nothing>("audit") { delay(25); emit(Audited) }
    val run = useCase<Int, Nothing, List<Event>>("Save") {
      startWith { it }.thenLaunch(cancelled).thenLaunch(audit).awaitLaunched().result { events }
    }

    val events = assertIs<Either.Right<List<Event>>>(run(1)).value
    assertEquals(Audited, events.filterIsInstance<Audited>().single())
    assertEquals(LaunchedFailureEvent("mail", "An exception occurred"), events.filterIsInstance<LaunchedFailureEvent>().single())
  }

  @Test
  fun `cancelling and returning without suspension still records a failed launch`() = runTest {
    val cancelThenReturn = workflow<Int, Unit, Nothing>("mail") { currentCoroutineContext().cancel() }
    val run = useCase<Int, Nothing, Int>("Save", config = config) {
      startWith { it }.thenLaunch(cancelThenReturn).result { it }
    }

    assertEquals(Either.Right(1), run(1))
    assertFalse(summaries.single().executions.single { it.workflowId == "mail" }.succeeded)
  }

  private fun withWorker(work: suspend WorkflowStepScope<Nothing>.() -> Unit): UseCase<Int, Failure<Nothing>, List<Event>> {
    val audit = workflow<Int, Unit, Nothing>("audit") {
      CoroutineScope(currentCoroutineContext()).launch {
        delay(10)
        work()
      }
    }
    return useCase("Save") { startWith { it }.thenLaunch(audit).result { events } }
  }

  @Test
  fun `a worker attached directly to the launch can finish emitting events`() = runTest {
    val run = withWorker { emit(Audited) }
    assertEquals(Either.Right(listOf<Event>(Audited)), run(1))
  }

  @Test
  fun `a worker defect stays inside the launch`() = runTest {
    val run = withWorker { error("worker defect") }
    assertEquals(Either.Right(listOf<Event>(LaunchedFailureEvent("audit", "An exception occurred"))), run(1))
  }

  @Test
  fun `caller cancellation stops at await even if the child has finished`() = runTest {
    var childFinished = false
    var reachedShipping = false
    val done = workflow<Int, Unit, Nothing>("mail") { childFinished = true }
    val run = useCase<Int, Nothing, Int>("Save") {
      startWith { it }
        .thenLaunch(done)
        .then("cancel") {
          delay(1)
          currentCoroutineContext().cancel()
          it
        }
        .awaitLaunched()
        .then("ship") { reachedShipping = true; it }
        .result { it }
    }

    assertFailsWith<CancellationException> { run(1) }
    assertTrue(childFinished)
    assertFalse(reachedShipping)
  }
}

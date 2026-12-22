@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.pipeline

import arrow.core.Either
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class UseCaseTimeoutTest {
  private val failures = mutableListOf<Failure<Nothing>>()
  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  private fun mapFailure(failure: Failure<Nothing>): String {
    failures += failure
    return "failed"
  }

  private fun assertLocalTimeout(result: Either<String, Int>, vararg completed: String) {
    assertEquals(Either.Left("failed"), result)
    assertIs<TimeoutCancellationException>(assertIs<Failure.Unexpected>(failures.single()).cause)
    val summary = summaries.single()
    assertFalse(summary.succeeded)
    assertEquals(RootErrorInfo("TimeoutCancellationException", true, null, null), summary.rootError)
    assertEquals(completed.toList(), summary.executions.map { it.workflowId })
    assertTrue(summary.executions.all { it.succeeded })
  }

  @Test
  fun `a local startWith timeout reaches the mapper and stops before the first step`() = runTest {
    val run: UseCase<Int, String, Int> = useCase("Start", errors = ::mapFailure, config = config) {
      startWith<Int> { withTimeout(10.milliseconds) { awaitCancellation() } }
        .then("work") { it }
        .result { it }
    }

    assertLocalTimeout(run(1))
  }

  @Test
  fun `a local startWith timeout in an appended pipeline stops before its steps`() = runTest {
    val run: UseCase<Int, String, Int> = useCase("Append", errors = ::mapFailure, config = config) {
      val nested = startWith<Int> { withTimeout(10.milliseconds) { awaitCancellation() } }
        .then("inner") { it }
      startWith { it }.then("outer") { it }.then(nested).result { it }
    }

    assertLocalTimeout(run(1), "outer")
  }

  @Test
  fun `a local result timeout preserves the completed step in the failure summary`() = runTest {
    val run: UseCase<Int, String, Int> = useCase("Project", errors = ::mapFailure, config = config) {
      startWith { it }
        .then("work") { it }
        .result { withTimeout(10.milliseconds) { awaitCancellation() } }
    }

    assertLocalTimeout(run(1), "work")
  }

  @Test
  fun `an earlier caller deadline in startWith bypasses the mapper and summary`() = runTest {
    val run: UseCase<Int, String, Int> = useCase("Start", errors = ::mapFailure, config = config) {
      startWith<Int> { withTimeout(1.seconds) { awaitCancellation() } }.result { it }
    }

    assertNull(withTimeoutOrNull(10.milliseconds) { run(1) })
    assertTrue(failures.isEmpty())
    assertTrue(summaries.isEmpty())
  }

  @Test
  fun `cancelling the caller during result bypasses the mapper and summary`() = runTest {
    val run: UseCase<Int, String, Int> = useCase("Project", errors = ::mapFailure, config = config) {
      startWith { it }.result { awaitCancellation() }
    }

    val request = launch(start = CoroutineStart.UNDISPATCHED) { val _ = run(1) }
    request.cancelAndJoin()
    assertTrue(request.isCancelled)
    assertTrue(failures.isEmpty())
    assertTrue(summaries.isEmpty())
  }
}

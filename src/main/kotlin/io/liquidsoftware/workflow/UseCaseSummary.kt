@file:MustUseReturnValues

package io.liquidsoftware.workflow

import java.time.Instant
import kotlin.time.Duration

/** How a use case or a step ended. */
public enum class Outcome {
  Succeeded,

  /** It raised an error the application declared. */
  Failed,

  /** It threw an exception nobody expected. */
  Crashed,

  /** The caller cancelled or gave up waiting, or a time limit or a failing neighbor stopped it. */
  Cancelled,
}

/** One step that ran. [startedAt] is wall-clock time for display. [duration] comes from a monotonic clock. */
public class StepRun internal constructor(
  public val name: String,
  public val outcome: Outcome,
  public val startedAt: Instant,
  public val duration: Duration,
) {
  override fun toString(): String = "StepRun(name=$name, outcome=$outcome, duration=$duration)"
}

/**
 * What one run of a use case did, for metrics, tracing or your own logging. Receive it with
 * [UseCaseConfigBuilder.onSummary].
 *
 * `toString` leaves out [failure] and [logFields], because they can hold user data.
 */
public class UseCaseSummary internal constructor(
  /** The name passed to [useCase]. */
  public val useCaseName: String,
  public val outcome: Outcome,
  public val duration: Duration,
  /** Every step that ran, in the order they finished, including launched steps and undos. */
  public val steps: List<StepRun>,
  /** The step that failed, or that was running when the use case was cancelled. `null` if it stopped between steps. */
  public val stoppedAt: String?,
  /** The raised error or the exception itself. `null` unless the use case failed or crashed. */
  public val failure: Failure<Any?>?,
  /** How many events the use case emitted. */
  public val eventsCount: Int,
  /** Names of launched steps that failed or ran out of time. They never change the [outcome]. */
  public val launchedFailures: List<String>,
  /** The [UseCaseContext.CORRELATION_ID] the caller passed. */
  public val correlationId: String?,
  /** Fields added with [UseCaseScope.logField]. */
  public val logFields: Map<String, Any?>,
) {
  /** The class name of the raised error or the exception. */
  public val errorType: String?
    get() = when (failure) {
      null -> null
      is Failure.Raised -> failure.error?.let { it::class.simpleName } ?: "null"
      is Failure.Unexpected -> failure.cause::class.simpleName ?: "Throwable"
    }

  override fun toString(): String = "UseCaseSummary(${builtInFields().entries.joinToString()})"

  /** One line of `key=value` pairs. A built-in key wins over a field of the same name. */
  internal fun toLogLine(): String = (logFields - builtInFields().keys).let { builtInFields() + it }
    .entries.joinToString(" ") { (key, value) -> "$key=$value" }

  private fun builtInFields(): Map<String, Any?> = buildMap {
    put("name", useCaseName)
    put("outcome", outcome.name.lowercase())
    put("durationMs", duration.inWholeMilliseconds)
    put("steps", steps.size)
    put("events", eventsCount)
    stoppedAt?.let { put("stoppedAt", it) }
    errorType?.let { put("errorType", it) }
    if (launchedFailures.isNotEmpty()) put("launchedFailures", launchedFailures.joinToString(","))
  }
}

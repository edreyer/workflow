@file:MustUseReturnValues

package io.liquidsoftware.workflow

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.TimeSource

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

/**
 * One step that ran. [startedAt] is wall-clock time for display. [duration] comes from a monotonic clock.
 *
 * `toString` leaves out [failure], because it can hold user data.
 */
public class StepRun internal constructor(
  public val name: String,
  /** The step that this one ran inside, whose [duration] includes this one's. `null` for most steps. */
  public val parent: StepRun?,
) {
  private val mark = TimeSource.Monotonic.markNow()
  private var thrown: Throwable? = null

  public val startedAt: Instant = Instant.now()
  public var duration: Duration = Duration.ZERO
    private set
  public var outcome: Outcome = Outcome.Succeeded
    private set

  /**
   * The raised error or the exception that ended the step, also when the use case went on after it. `null` for a
   * [Failed][Outcome.Failed] step if one of Arrow's own handlers around the step received the error, such as
   * `withError` or `either`, because Arrow shows it only to the handler.
   */
  public var failure: Failure<Any?>? = null
    private set

  /** The class name of the raised error or the exception. */
  public val errorType: String? get() = failure?.typeName

  internal fun end(outcome: Outcome, failure: Failure<Any?>? = null, thrown: Throwable? = null) {
    duration = mark.elapsedNow()
    this.outcome = outcome
    this.failure = failure
    this.thrown = thrown
  }

  /** Coroutines can rethrow a copy of an exception, with the original as its cause. */
  internal fun endedBy(exception: Throwable?): Boolean =
    thrown != null && (thrown === exception || thrown === exception?.cause)

  override fun toString(): String =
    "StepRun(name=$name, outcome=$outcome, duration=$duration${errorType?.let { ", errorType=$it" }.orEmpty()})"
}

/** The class name of the raised error or the exception, which is safe to log. */
internal val Failure<Any?>.typeName: String
  get() = when (this) {
    is Failure.Raised -> error?.let { it::class.simpleName } ?: "null"
    is Failure.Unexpected -> cause::class.simpleName ?: "Throwable"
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
  /** How many events the use case emitted, without those of [undoOnFailure][UseCaseScope.undoOnFailure] blocks that failed. */
  public val eventsCount: Int,
  /** Names of launched steps that failed or ran out of time. They never change the [outcome]. [steps] has their errors. */
  public val launchedFailures: List<String>,
  /** The [UseCaseContext.CORRELATION_ID] the caller passed. */
  public val correlationId: String?,
  /** Fields added with [UseCaseScope.logField]. */
  public val logFields: Map<String, Any?>,
) {
  /** The class name of the raised error or the exception. */
  public val errorType: String? get() = failure?.typeName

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

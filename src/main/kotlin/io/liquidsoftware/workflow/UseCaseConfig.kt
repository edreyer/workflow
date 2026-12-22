@file:MustUseReturnValues

package io.liquidsoftware.workflow

import kotlin.time.Duration

/**
 * Settings shared by use cases. Build one with [useCaseConfig] at startup and pass it to each [useCase]. Use cases
 * built without one use [Default].
 */
public class UseCaseConfig internal constructor(
  internal val summaryListeners: List<(UseCaseSummary) -> Unit> = emptyList(),
  internal val eventListeners: List<suspend (List<Event>) -> Unit> = emptyList(),
  internal val launchTimeout: Duration? = null,
  internal val undoTimeout: Duration? = null,
  internal val logExceptionMessages: Boolean = false,
) {
  public companion object {
    /** No listeners, no time limits, and no exception messages in the log. */
    public val Default: UseCaseConfig = UseCaseConfig()
  }
}

/**
 * Builds a [UseCaseConfig]. To adjust an application-wide config for one use case, pass it as [base].
 *
 * ```kotlin
 * val config = useCaseConfig {
 *   onSummary { summary -> metrics.record(summary) }
 *   onEvents { events -> events.forEach { bus.publish(it) } }
 * }
 * ```
 */
public fun useCaseConfig(
  base: UseCaseConfig = UseCaseConfig.Default,
  configure: UseCaseConfigBuilder.() -> Unit,
): UseCaseConfig = UseCaseConfigBuilder(base).apply(configure).build()

/** Receiver of [useCaseConfig]. */
public class UseCaseConfigBuilder internal constructor(base: UseCaseConfig) {
  private val summaryListeners = base.summaryListeners.toMutableList()
  private val eventListeners = base.eventListeners.toMutableList()
  private var launchTimeout = base.launchTimeout
  private var undoTimeout = base.undoTimeout
  private var logExceptionMessages = base.logExceptionMessages

  /**
   * Calls [listener] once per run, however it ended: succeeded, failed, crashed or cancelled. It runs on the
   * caller's coroutine, so hand slow work to something else. Exceptions it throws are logged and ignored.
   */
  public fun onSummary(listener: (UseCaseSummary) -> Unit) {
    summaryListeners += listener
  }

  /**
   * Calls [listener] after a use case succeeds, with every event it emitted, in order. A use case that fails or
   * emits nothing doesn't call it. The caller waits for it. Exceptions it throws are logged and ignored, because
   * the work is already done.
   *
   * An event is lost if the process stops first. When that matters, save the event in the same transaction as
   * the data it describes.
   */
  public fun onEvents(listener: suspend (events: List<Event>) -> Unit) {
    eventListeners += listener
  }

  /** Limits [UseCaseScope.launch] work that sets no timeout of its own. There is no limit by default. */
  public fun launchTimeout(value: Duration) {
    require(value.isPositive()) { "launchTimeout must be positive" }
    launchTimeout = value
  }

  /**
   * Limits each undo of a [step][UseCaseScope.step]. There is no limit by default. The caller waits for undos even after
   * it has given up, so one that hangs blocks it. An undo that runs out of time is logged, and the next one starts.
   *
   * Like every time limit in coroutines, this can't interrupt a blocking call. Give the client that makes it a timeout.
   */
  public fun undoTimeout(value: Duration) {
    require(value.isPositive()) { "undoTimeout must be positive" }
    undoTimeout = value
  }

  /**
   * Whether the log of a crash includes exception messages. They can hold user data, so by default the log shows
   * each exception's class and stack trace with its message redacted.
   */
  public fun logExceptionMessages(value: Boolean) {
    logExceptionMessages = value
  }

  internal fun build(): UseCaseConfig =
    UseCaseConfig(summaryListeners.toList(), eventListeners.toList(), launchTimeout, undoTimeout, logExceptionMessages)
}

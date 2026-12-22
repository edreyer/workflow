package io.liquidsoftware.workflow.prototype.next

import io.liquidsoftware.workflow.Event
import kotlin.time.Duration

/** Settings shared by use cases. Build one with [useCaseConfig] at startup. */
public class UseCaseConfig internal constructor(
  internal val summaryListeners: List<(UseCaseSummary) -> Unit> = emptyList(),
  internal val eventListeners: List<suspend (List<Event>) -> Unit> = emptyList(),
  internal val launchTimeout: Duration? = null,
  internal val logExceptionMessages: Boolean = false,
) {
  public companion object { public val Default: UseCaseConfig = UseCaseConfig() }
}

public fun useCaseConfig(configure: UseCaseConfigBuilder.() -> Unit): UseCaseConfig =
  UseCaseConfigBuilder().apply(configure).build()

public class UseCaseConfigBuilder internal constructor() {
  private val summaryListeners = mutableListOf<(UseCaseSummary) -> Unit>()
  private val eventListeners = mutableListOf<suspend (List<Event>) -> Unit>()

  /** The limit for launched work that sets none of its own. */
  public var launchTimeout: Duration? = null
    set(value) { require(value == null || value.isPositive()) { "launchTimeout must be positive" }; field = value }

  /** Whether the crash log includes exception messages. They can hold user data, so the default is `false`. */
  public var logExceptionMessages: Boolean = false

  /** Called once per run, however it ended. */
  public fun onSummary(listener: (UseCaseSummary) -> Unit) { summaryListeners += listener }

  /** Called with every emitted event, in order, after the use case succeeds. */
  public fun onEvents(listener: suspend (List<Event>) -> Unit) { eventListeners += listener }

  internal fun build() = UseCaseConfig(summaryListeners.toList(), eventListeners.toList(), launchTimeout, logExceptionMessages)
}

public enum class Outcome { Succeeded, Failed, Cancelled }

/** One step that ran. */
public data class StepRun(val name: String, val outcome: Outcome, val duration: Duration)

/** What one run did. [stoppedAt] is the step that failed, or that was running when the caller cancelled. */
public data class UseCaseSummary(
  val useCase: String,
  val outcome: Outcome,
  val duration: Duration,
  val steps: List<StepRun>,
  val stoppedAt: String?,
  val errorType: String?,
  val eventsCount: Int,
  val launchedFailures: List<String>,
  val correlationId: String?,
  val logFields: Map<String, Any?>,
) {
  internal fun toLogLine(): String = buildList {
    add("name=$useCase outcome=${outcome.name.lowercase()} durationMs=${duration.inWholeMilliseconds} steps=${steps.size}")
    stoppedAt?.let { add("stoppedAt=$it") }
    errorType?.let { add("errorType=$it") }
    logFields.forEach { (name, value) -> add("$name=$value") }
  }.joinToString(" ")
}

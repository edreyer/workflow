@file:MustUseReturnValues

package io.liquidsoftware.workflow

import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import kotlin.time.Duration

private val useCaseLogger = LoggerFactory.getLogger("io.liquidsoftware.workflow.UseCase")

public enum class OutcomeStyle {
  Plain,
  AnsiColor,
}

public enum class DefaultSummaryFields {
  Disabled,
  Enabled,
}

/**
 * Logging and summary settings for use cases. Build one with [useCaseConfig] at application
 * startup and pass it to each `useCase`; use cases built without one use [Default].
 */
public class UseCaseConfig private constructor(
  internal val outcomeStyle: OutcomeStyle,
  internal val defaultSummaryFields: DefaultSummaryFields,
  internal val summaryListeners: List<(UseCaseSummary) -> Unit>,
  internal val launchTimeout: Duration?,
  internal val logExceptionMessages: Boolean,
) {
  internal fun copy(
    outcomeStyle: OutcomeStyle = this.outcomeStyle,
    defaultSummaryFields: DefaultSummaryFields = this.defaultSummaryFields,
    summaryListeners: List<(UseCaseSummary) -> Unit> = this.summaryListeners,
    launchTimeout: Duration? = this.launchTimeout,
    logExceptionMessages: Boolean = this.logExceptionMessages,
  ): UseCaseConfig =
    UseCaseConfig(outcomeStyle, defaultSummaryFields, summaryListeners, launchTimeout, logExceptionMessages)

  public companion object {
    /**
     * Plain outcomes, default summary fields enabled, no summary listeners, no launch timeout, and no exception
     * messages in crash logs.
     */
    public val Default: UseCaseConfig =
      UseCaseConfig(
        OutcomeStyle.Plain,
        DefaultSummaryFields.Enabled,
        emptyList(),
        launchTimeout = null,
        logExceptionMessages = false,
      )
  }
}

/**
 * Builds a [UseCaseConfig], starting from [base]. Pass an application-wide config as [base] to
 * adjust it for one use case.
 *
 * ```kotlin
 * val appConfig = useCaseConfig { onSummary { summary -> metrics.record(summary) } }
 * val placeOrder = useCase("PlaceOrder", config = appConfig) { ... }
 * ```
 */
public fun useCaseConfig(
  base: UseCaseConfig = UseCaseConfig.Default,
  configure: UseCaseConfigBuilder.() -> Unit,
): UseCaseConfig = UseCaseConfigBuilder(base).apply(configure).build()

/**
 * Receiver of [useCaseConfig].
 */
@WorkflowDsl
public class UseCaseConfigBuilder internal constructor(private var config: UseCaseConfig) {
  /** Plain `outcome=success`, or ANSI-colored outcomes for local console logs. */
  public fun outcomeStyle(value: OutcomeStyle) {
    config = config.copy(outcomeStyle = value)
  }

  /** Whether finish logs include duration, counts and, on failure, the step ID and error type. */
  public fun defaultSummaryFields(value: DefaultSummaryFields) {
    config = config.copy(defaultSummaryFields = value)
  }

  /**
   * Calls [listener] once when the pipeline produces a success or failure. If the error mapper
   * throws, the listener receives a summary of the original failure before the exception propagates.
   * Cancellation before an outcome skips the summary. Listeners run on the caller's coroutine.
   * Exceptions they throw are logged and ignored.
   */
  public fun onSummary(listener: (UseCaseSummary) -> Unit) {
    config = config.copy(summaryListeners = config.summaryListeners + listener)
  }

  /**
   * Limits how long `thenLaunch` work may run when the call passes no `timeout` of its own. The use
   * case waits for launched work before it returns, even when a step fails, so this bounds that
   * wait. Work that runs longer is cancelled and reported as a launched failure.
   */
  public fun launchTimeout(value: Duration) {
    require(value.isPositive()) { "launchTimeout must be positive" }
    config = config.copy(launchTimeout = value)
  }

  /**
   * Whether the ERROR log of a crash includes exception messages. They can hold user data, so by default
   * the log shows each exception's class and stack trace with its message redacted.
   */
  public fun logExceptionMessages(value: Boolean) {
    config = config.copy(logExceptionMessages = value)
  }

  internal fun build(): UseCaseConfig = config
}

internal data class UseCaseLogField(
  val name: String,
  val value: Any?,
)

private val reservedUseCaseLogFieldNames = setOf("name", "outcome", "durationMs", "events", "workflows")

/**
 * Receiver of logging field blocks. Field names must be non-blank and must not reuse the built-in
 * names `name`, `outcome`, `durationMs`, `events`, or `workflows`.
 */
@WorkflowDsl
public class UseCaseLogFieldCollector internal constructor() {
  private val fields = mutableListOf<UseCaseLogField>()

  public fun field(name: String, value: Any?) {
    require(name.isNotBlank()) { "log field name must not be blank" }
    require(name !in reservedUseCaseLogFieldNames) { "log field name is reserved: $name" }
    fields += UseCaseLogField(name, value)
  }

  internal fun toFields(): List<UseCaseLogField> = fields.toList()
}

internal class UseCaseLogging<E, S>(
  val success: List<UseCaseLogFieldCollector.(WorkflowResult<S>) -> Unit> = emptyList(),
  val failure: (UseCaseLogFieldCollector.(E) -> Unit)? = null,
)

/**
 * Receiver of [UseCaseDefinition.logging].
 */
@WorkflowDsl
public class UseCaseLoggingBuilder<E, S> internal constructor(existing: UseCaseLogging<E, S>) {
  private val success = existing.success.toMutableList()
  private var failure = existing.failure

  /** Adds fields from the final state, events, and context when the use case succeeds. */
  public fun success(fields: UseCaseLogFieldCollector.(result: WorkflowResult<S>) -> Unit) {
    success += fields
  }

  /**
   * Adds fields from the original [Failure] after the `errors` mapper returns.
   * Skipped if the mapper throws. Can be set once.
   */
  public fun failure(fields: UseCaseLogFieldCollector.(error: E) -> Unit) {
    check(failure == null) { "failure logging can only be configured once" }
    failure = fields
  }

  internal fun build(): UseCaseLogging<E, S> = UseCaseLogging(success.toList(), failure)
}

internal fun <E, S, O> UseCaseLogging<E, S>.fieldsFor(
  useCaseName: String,
  result: WorkflowResult<S>?,
  outcome: arrow.core.Either<E, O>,
): List<UseCaseLogField> {
  val blocks: List<UseCaseLogFieldCollector.() -> Unit> = when (outcome) {
    is arrow.core.Either.Right -> if (result == null) emptyList() else success.map { block -> { block(result) } }
    is arrow.core.Either.Left -> listOfNotNull(failure?.let { block -> { block(outcome.value) } })
  }
  return blocks.flatMap { block ->
    try {
      UseCaseLogFieldCollector().apply(block).toFields()
    } catch (ex: Exception) {
      logUseCaseProjectionFailure(useCaseName, ex)
      emptyList()
    }
  }
}

internal fun logUseCaseStarted(useCaseName: String) {
  if (useCaseLogger.isDebugEnabled) {
    useCaseLogger.debug("UseCase invocation started name={}", useCaseName)
  }
}

internal fun logUseCaseFinished(
  config: UseCaseConfig,
  summary: UseCaseSummary,
  extraFields: () -> List<UseCaseLogField> = { emptyList() },
) {
  if (!useCaseLogger.isDebugEnabled) return

  val fields = buildList {
    add(UseCaseLogField("name", summary.useCaseName))
    add(UseCaseLogField("outcome", config.renderOutcome(summary.succeeded)))
    if (config.defaultSummaryFields == DefaultSummaryFields.Enabled) {
      add(UseCaseLogField("durationMs", summary.duration.inWholeMilliseconds))
      add(UseCaseLogField("events", summary.eventsCount))
      add(UseCaseLogField("workflows", summary.executions.size))
      summary.rootError?.let { error ->
        error.workflowId?.let { add(UseCaseLogField("failedStep", it)) }
        add(UseCaseLogField("errorType", error.type))
      }
    }
    addAll(extraFields())
  }.associateBy { it.name }.values

  val message = "UseCase invocation finished ${fields.joinToString(" ") { "${it.name}={}" }}"
  useCaseLogger.debug(message, *fields.map { it.value }.toTypedArray())
}

private fun UseCaseConfig.renderOutcome(succeeded: Boolean): String {
  val outcome = if (succeeded) "success" else "failure"
  return when (outcomeStyle) {
    OutcomeStyle.Plain -> outcome
    OutcomeStyle.AnsiColor -> if (succeeded) "\u001B[32m$outcome\u001B[0m" else "\u001B[31m$outcome\u001B[0m"
  }
}

/** An exception is a bug or an outage, so it always reaches the log. Raised errors are the application's to report. */
internal fun logUseCaseCrash(config: UseCaseConfig, useCaseName: String, stepId: String?, cause: Throwable) {
  val shown = if (config.logExceptionMessages) cause else cause.withoutMessages()
  useCaseLogger.error("UseCase crashed name={} step={}", useCaseName, stepId ?: "none", shown)
}

/** Stands in for an exception in logs, with the same stack trace, causes and suppressed exceptions. */
private class RedactedException(original: Throwable) : RuntimeException("${original.javaClass.name} (message redacted)") {
  init {
    stackTrace = original.stackTrace
  }

  override fun fillInStackTrace(): Throwable = this
  override fun toString(): String = message.orEmpty()
}

/** Exceptions can form a cycle, so each is copied once. */
private fun Throwable.withoutMessages(seen: MutableMap<Throwable, Throwable> = IdentityHashMap()): Throwable =
  seen[this] ?: RedactedException(this).also { copy ->
    seen[this] = copy
    cause?.let { val _ = copy.initCause(it.withoutMessages(seen)) }
    suppressed.forEach { copy.addSuppressed(it.withoutMessages(seen)) }
  }

internal fun logUseCaseProjectionFailure(useCaseName: String, error: Throwable) {
  if (useCaseLogger.isDebugEnabled) {
    useCaseLogger.debug(
      "UseCase logging projection failed name={} error={}",
      useCaseName,
      error::class.simpleName ?: "Throwable",
    )
  }
}

internal fun notifySummaryListeners(config: UseCaseConfig, summary: UseCaseSummary) {
  config.summaryListeners.forEach { listener ->
    try {
      listener(summary)
    } catch (ex: Exception) {
      useCaseLogger.warn("UseCase summary listener failed name={} error={}", summary.useCaseName, ex::class.simpleName)
    }
  }
}

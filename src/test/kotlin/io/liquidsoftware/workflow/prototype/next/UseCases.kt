package io.liquidsoftware.workflow.prototype.next

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.fold
import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.ParallelErrorPolicy
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.WorkflowContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.util.IdentityHashMap
import kotlin.time.Duration
import kotlin.time.TimeSource

// PROTOTYPE of the whole target API with every proposed improvement applied. It stands alone: it shares only Event,
// Failure, UseCase, WorkflowContext and ParallelErrorPolicy with the library, and uses none of its pipeline code.
//
// `step`, `parallel` and `launch` take plain blocks, so `raise` and `ensure` inside them reach the nearest enclosing
// `Raise`. That is why Arrow's `withError`, `retry` and `either` work both inside and around a step.

private val log = LoggerFactory.getLogger("io.liquidsoftware.workflow.UseCase")

/** Builds a use case from a block that takes the input and returns the output. */
public fun <I, E, O> useCase(
  name: String,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend UseCaseScope<E>.(input: I) -> O,
): UseCase<I, Failure<E>, O> = useCase(name, { it }, config, body)

/** As above, and maps each [Failure] to the application's own error type [R]. */
public fun <I, E, R, O> useCase(
  name: String,
  errors: (Failure<E>) -> R,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend UseCaseScope<E>.(input: I) -> O,
): UseCase<I, R, O> = UseCase { input, context ->
  val correlationId = context[WorkflowContext.CORRELATION_ID]
  val mdc = MDC.getCopyOfContextMap().orEmpty() + listOfNotNull(correlationId?.let { "correlationId" to it })
  withContext(MDCContext(mdc)) { Run(name, config, context).execute<E, O> { body(input) }.mapLeft(errors) }
}

/** The receiver of a use case: an Arrow [Raise] for its error type [E] that can also run named steps. */
public class UseCaseScope<in E> internal constructor(raise: Raise<E>, private val run: Run) : Raise<E> by raise {
  /** Request metadata the caller passed, such as a correlation ID. */
  public val context: WorkflowContext get() = run.context

  /** Records a domain event. `onEvents` receives them all once the use case succeeds. */
  public fun emit(event: Event) { run.events.add(event) }

  /** Adds a field to the finish log and the summary. */
  public fun logField(name: String, value: Any?) { run.logFields.add(name to value) }

  /**
   * Runs [block] as a named step and returns its value. If the use case fails or is cancelled later, [undo] runs with
   * that value. Undos run in reverse order.
   */
  public suspend fun <A> step(name: String, undo: (suspend (A) -> Unit)? = null, block: suspend () -> A): A {
    val value = run.record(name) { block() }
    if (undo != null) run.undos.add(Undo(name) { undo(value) })
    return value
  }

  /** Runs [block], and runs [handler] instead when it raises an error. Exceptions are not handled. */
  public suspend fun <F, A> recover(block: suspend UseCaseScope<F>.() -> A, handler: suspend (error: F) -> A): A =
    arrow.core.raise.recover({ UseCaseScope(this, run).block() }) { handler(it) }

  /** Starts work the outcome doesn't depend on. The use case still waits for it before it returns. */
  public fun launch(name: String, timeout: Duration? = run.config.launchTimeout, block: suspend () -> Unit) {
    val _ = run.background.launch {
      try {
        run.record(name) { if (timeout == null) block() else withTimeout(timeout) { block() } }
      } catch (failure: Throwable) {
        if (!isActive) throw failure
        run.launchedFailures.add(name)
        if (failure.isCrash()) run.logCrash(failure, name)
      }
    }
  }

  /** Runs both blocks at once. Each can hold any number of steps. */
  public suspend fun <A, B> parallel(
    a: suspend () -> A,
    b: suspend () -> B,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Pair<A, B> = branches(listOf(a, b), policy).let { @Suppress("UNCHECKED_CAST") (it[0] as A to it[1] as B) }

  /** Runs three blocks at once. */
  public suspend fun <A, B, C> parallel(
    a: suspend () -> A,
    b: suspend () -> B,
    c: suspend () -> C,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Triple<A, B, C> =
    branches(listOf(a, b, c), policy).let { @Suppress("UNCHECKED_CAST") Triple(it[0] as A, it[1] as B, it[2] as C) }

  /** Runs [block] for every item at once and keeps the order of the results. */
  public suspend fun <T, A> parallel(
    items: Iterable<T>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    block: suspend (T) -> A,
  ): List<A> = branches(items.map { item -> { block(item) } }, policy)

  /** Fails with the first error in the order the blocks were written. */
  private suspend fun <A> branches(blocks: List<suspend () -> A>, policy: ParallelErrorPolicy): List<A> {
    val results = coroutineScope {
      val jobs = blocks.map { block -> async { runCatching { block() } } }
      if (policy == ParallelErrorPolicy.FailFast) {
        jobs.forEach { job -> launch { if (job.await().isFailure) jobs.forEach { it.cancel() } } }
      }
      jobs.joinAll()
      jobs.mapNotNull { if (it.isCancelled) null else it.await() }
    }
    return results.map { it.getOrThrow() }
  }
}

/** Everything one invocation collects. */
internal class Run(private val name: String, val config: UseCaseConfig, val context: WorkflowContext) {
  val events = Synced<Event>()
  val undos = Synced<Undo>()
  val launchedFailures = Synced<String>()
  val logFields = Synced<Pair<String, Any?>>()
  lateinit var background: CoroutineScope

  private val steps = Synced<StepRun>()
  private val stepsBehind = IdentityHashMap<Throwable, String>()
  private val started = TimeSource.Monotonic.markNow()
  private var failedStep: String? = null

  suspend fun <E, O> execute(body: suspend UseCaseScope<E>.() -> O): Either<Failure<E>, O> {
    log.debug("UseCase started name={}", name)
    val outcome: Either<Failure<E>, O> = try {
      fold<E, O, Either<Failure<E>, O>>(
        block = {
          val raise = this
          coroutineScope { // waits for launched work, also after a failure
            background = this
            runCatching { UseCaseScope(raise, this@Run).body() }.onFailure { failure ->
              failedStep = stepBehind(failure)
              undoAll()
            }
          }.getOrThrow()
        },
        catch = { Either.Left(Failure.Unexpected(it)) },
        recover = { Either.Left(Failure.Raised(it)) },
        transform = { Either.Right(it) },
      )
    } catch (ex: CancellationException) {
      if (!currentCoroutineContext().isActive) {
        finish(Outcome.Cancelled, null)
        throw ex
      }
      Either.Left(Failure.Unexpected(ex)) // the body's own withTimeout, not the caller's
    }
    outcome.onLeft { if (it is Failure.Unexpected) logCrash(it.cause, failedStep) }
    finish(if (outcome.isRight()) Outcome.Succeeded else Outcome.Failed, outcome.leftOrNull())
    if (outcome.isRight()) deliverEvents()
    return outcome
  }

  suspend fun <A> record(step: String, block: suspend () -> A): A {
    require(step.isNotBlank()) { "a step needs a name" }
    val began = TimeSource.Monotonic.markNow()
    var outcome = Outcome.Succeeded
    try {
      return block()
    } catch (failure: Throwable) {
      outcome = if (currentCoroutineContext().isActive) Outcome.Failed else Outcome.Cancelled
      // The innermost step sees a failure first, so it keeps the blame.
      val _ = synchronized(stepsBehind) { stepsBehind.putIfAbsent(failure, step) }
      throw failure
    } finally {
      steps.add(StepRun(step, outcome, began.elapsedNow()))
    }
  }

  // Coroutines can rethrow a copy with the original as its cause.
  private fun stepBehind(failure: Throwable): String? =
    synchronized(stepsBehind) { stepsBehind[failure] ?: failure.cause?.let { stepsBehind[it] } }

  private suspend fun undoAll() = withContext(NonCancellable) {
    undos.snapshot().asReversed().forEach { undo ->
      try { record("undo ${undo.step}") { undo.action() } } catch (ex: Exception) { logCrash(ex, "undo ${undo.step}") }
    }
  }

  private suspend fun deliverEvents() {
    val emitted = events.snapshot().ifEmpty { return }
    config.eventListeners.forEach { listener ->
      try {
        listener(emitted)
      } catch (ex: Exception) {
        currentCoroutineContext().let { if (!it.isActive) throw ex }
        logCrash(ex, "onEvents")
      }
    }
  }

  /** Raised errors are the application's to report. An exception is a bug, so it always reaches the log. */
  fun logCrash(cause: Throwable, step: String?) {
    val shown = if (config.logExceptionMessages) cause else RedactedException(cause)
    log.error("UseCase crashed name={} step={}", name, step ?: "none", shown)
  }

  private fun finish(outcome: Outcome, failure: Failure<Any?>?) {
    val ran = steps.snapshot()
    val summary = UseCaseSummary(
      useCase = name,
      outcome = outcome,
      duration = started.elapsedNow(),
      steps = ran,
      stoppedAt = if (outcome == Outcome.Cancelled) ran.firstOrNull { it.outcome == outcome }?.name else failedStep,
      errorType = when (failure) {
        null -> null
        is Failure.Raised -> failure.error?.let { it::class.simpleName }
        is Failure.Unexpected -> failure.cause::class.simpleName
      },
      eventsCount = events.snapshot().size,
      launchedFailures = launchedFailures.snapshot(),
      correlationId = context[WorkflowContext.CORRELATION_ID],
      logFields = logFields.snapshot().toMap(),
    )
    log.debug("UseCase finished {}", summary.toLogLine())
    config.summaryListeners.forEach { listener ->
      try { listener(summary) } catch (ex: Exception) { logCrash(ex, "onSummary") }
    }
  }
}

internal class Undo(val step: String, val action: suspend () -> Unit)

/** A list that parallel steps can append to. */
internal class Synced<T> {
  private val items = mutableListOf<T>()
  fun add(item: T) { val _ = synchronized(items) { items.add(item) } }
  fun snapshot(): List<T> = synchronized(items) { items.toList() }
}

/** An exception or an expired timeout, as opposed to a raised error, which Arrow throws as a cancellation. */
private fun Throwable.isCrash(): Boolean = this !is CancellationException || this is TimeoutCancellationException

/** Prints as the original exception with its stack trace and causes, but without any message. */
private class RedactedException(private val original: Throwable) :
  RuntimeException(null, original.cause?.let(::RedactedException), false, true) {
  init { stackTrace = original.stackTrace }
  override fun toString(): String = "${original::class.qualifiedName} (message redacted)"
}

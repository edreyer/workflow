@file:MustUseReturnValues

package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.DelicateRaiseApi
import arrow.core.raise.Raise
import arrow.core.raise.RaiseCancellationException
import arrow.core.raise.either
import arrow.core.raise.fold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.time.Instant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.jvm.internal.CoroutineStackFrame
import kotlin.time.Duration
import kotlin.time.TimeSource

private val log = LoggerFactory.getLogger("io.liquidsoftware.workflow.UseCase")

/** Everything one invocation of a use case collects, and the code that ends it. */
internal class UseCaseRun(private val name: String, val config: UseCaseConfig, val context: UseCaseContext) {
  val events = SharedList<Event>()
  val fields = SharedList<Pair<String, Any?>>()

  private val steps = SharedList<StepRun>()
  private val undos = SharedList<suspend () -> Unit>()
  private val launchedFailures = SharedList<String>()
  private val started = TimeSource.Monotonic.markNow()
  private lateinit var launched: CoroutineScope
  private var stoppedBy: Throwable? = null

  suspend fun <E, O> execute(body: suspend (Raise<E>, UseCaseScope) -> O): Either<Failure<E>, O> {
    log.debug("UseCase started name={}", name)
    val result: Either<Failure<E>, O> = try {
      fold<E, O, Either<Failure<E>, O>>(
        block = {
          try {
            // Launched work can still raise after the body has ended, so the scope that waits for it is inside the
            // fold. The body's failure leaves that scope as a value, because an exception would cancel the work.
            coroutineScope {
              launched = this
              runCatching { body(this@fold, UseCaseScope(this@UseCaseRun)) }.onFailure { failure ->
                stoppedBy = failure
                // Once cancelled, this scope throws its own exception and drops what the body threw while cleaning up.
                if (!isActive && failure !is CancellationException) logCrash(stepBehind(failure), failure)
                undoAll()
              }
            }.getOrThrow()
          } catch (failure: Throwable) {
            undoAll() // What launched work did since, or everything if the caller gave up after the body ended.
            throw failure
          }
        },
        catch = { Either.Left(Failure.Unexpected(it)) },
        recover = { Either.Left(Failure.Raised(it)) },
        transform = { Either.Right(it) },
      )
    } catch (ex: CancellationException) {
      if (!currentCoroutineContext().isActive) {
        finish(Outcome.Cancelled, failure = null)
        throw ex
      }
      Either.Left(Failure.Unexpected(ex)) // The body's own withTimeout ran out, not the caller's.
    } catch (fatal: Throwable) { // Arrow leaves errors such as OutOfMemoryError to the caller.
      logCrash(stepBehind(fatal), fatal)
      finish(Outcome.Crashed, Failure.Unexpected(fatal))
      throw fatal
    }
    when (result) {
      is Either.Right -> {
        finish(Outcome.Succeeded, failure = null)
        deliverEvents()
      }
      is Either.Left -> when (val failure = result.value) {
        is Failure.Raised -> finish(Outcome.Failed, failure)
        is Failure.Unexpected -> {
          logCrash(stepBehind(failure.cause), failure.cause)
          finish(Outcome.Crashed, failure)
        }
      }
    }
    return result
  }

  suspend fun <A> record(step: String, block: suspend () -> A): A {
    val parent = currentCoroutineContext()[CurrentStep]?.takeIf { it.run === this }?.name
    val startedAt = Instant.now()
    val mark = TimeSource.Monotonic.markNow()
    var outcome = Outcome.Succeeded
    var failure: Failure<Any?>? = null
    var thrown: Throwable? = null
    try {
      return withElement(CurrentStep(this, step), block).also { value ->
        if (value is Either.Left<*>) {
          outcome = Outcome.Failed
          failure = Failure.Raised(value.value)
        }
      }
    } catch (ex: Throwable) {
      thrown = ex
      when {
        !currentCoroutineContext().isActive -> outcome = Outcome.Cancelled
        ex.isRaised() -> outcome = Outcome.Failed // Arrow doesn't tell which error it was. If nobody handles it, finish() can.
        else -> {
          outcome = Outcome.Crashed
          failure = Failure.Unexpected(ex)
        }
      }
      throw ex
    } finally {
      steps.add(StepRun(step, parent, outcome, startedAt, mark.elapsedNow(), failure, thrown))
    }
  }

  /**
   * Runs a step whose error can't reach the use case, because it is launched or an undo. The error becomes a value, for
   * [record] to see. The inner scope keeps a step that cancels its own job from ending the caller unreported.
   */
  private suspend fun recordApart(step: String, block: suspend (Raise<Any?>) -> Any?): Either<Any?, Any?> = record(step) {
    coroutineScope { either { block(this).also { if (it is Either.Left<*>) raise(it.value) } } }
  }

  /** Runs every block at once and fails with the first failure in their order. */
  suspend fun <A> inParallel(blocks: List<suspend () -> A>, policy: ParallelErrorPolicy): List<A> {
    val failures = SharedList<Throwable>()
    var thrown: Throwable? = null
    try {
      val results = coroutineScope {
        // Failures travel as values, because an exception would cancel the other blocks. The inner scope makes a block
        // that cancels its own job fail, or its result would just be missing.
        val jobs = blocks.map { block ->
          async {
            runCatching { coroutineScope { block() } }
              .onFailure { if (isActive || it !is CancellationException) failures.add(it) }
          }
        }
        if (policy == ParallelErrorPolicy.FailFast) {
          jobs.forEach { job -> val _ = launch { if (job.await().isFailure) jobs.forEach { it.cancel() } } }
        }
        jobs.joinAll()
        jobs.mapNotNull { job -> if (job.isCancelled) null else job.await() }
      }
      thrown = results.firstNotNullOfOrNull { it.exceptionOrNull() }
      return results.map { it.getOrThrow() }
    } finally {
      // At most one failure reaches the caller, so a crash behind it would go unseen.
      failures.snapshot().filterNot { it === thrown || it.isRaised() }.forEach { logCrash(stepBehind(it), it) }
    }
  }

  fun undoLater(step: String, undo: suspend (Raise<Any?>) -> Any?) {
    undos.add {
      try {
        val result = recordApart("undo $step", undo)
        if (result is Either.Left) {
          log.error("UseCase undo raised an error name={} step={} errorType={}", name, step, Failure.Raised(result.value).typeName)
        }
      } catch (failure: Throwable) {
        logCrash("undo $step", failure)
      }
    }
  }

  fun launch(step: String, timeout: Duration?, block: suspend (Raise<Any?>) -> Any?) {
    val _ = launched.launch {
      val result = try {
        if (timeout == null) recordApart(step, block) else withTimeoutOrNull(timeout) { recordApart(step, block) }
      } catch (failure: Throwable) {
        if (!isActive && failure is CancellationException) throw failure
        logCrash(step, failure)
        null
      }
      if (result !is Either.Right) launchedFailures.add(step)
    }
  }

  // A step inside another one ends first and keeps the blame.
  private fun stepBehind(failure: Throwable?): String? = steps.snapshot().firstOrNull { it.endedBy(failure) }?.name

  private suspend fun undoAll() = withContext(NonCancellable) {
    undos.drain().asReversed().forEach { undo -> undo() }
  }

  private fun finish(outcome: Outcome, failure: Failure<Any?>?) {
    val ran = steps.snapshot()
    ran.filter { it.failure == null && it.endedBy(stoppedBy) }.forEach { it.failure = failure }
    val summary = UseCaseSummary(
      useCaseName = name,
      outcome = outcome,
      duration = started.elapsedNow(),
      steps = ran,
      // Parallel and launched steps are cancelled one by one, without an exception that reaches the body.
      stoppedAt = stepBehind(stoppedBy) ?: if (outcome == Outcome.Cancelled) ran.lastOrNull { it.outcome == outcome }?.name else null,
      failure = failure,
      eventsCount = events.snapshot().size,
      launchedFailures = launchedFailures.snapshot(),
      correlationId = context[UseCaseContext.CORRELATION_ID],
      logFields = fields.snapshot().toMap(),
    )
    if (log.isDebugEnabled) log.debug("UseCase finished {}", summary.toLogLine())
    config.summaryListeners.forEach { listener ->
      try {
        listener(summary)
      } catch (ex: Exception) {
        logCrash("onSummary", ex)
      }
    }
  }

  /** The work is done, so its events are delivered even if the caller has given up in the meantime. */
  private suspend fun deliverEvents() = withContext(NonCancellable) {
    val emitted = events.snapshot()
    if (emitted.isNotEmpty()) config.eventListeners.forEach { listener ->
      try {
        listener(emitted)
      } catch (ex: Exception) {
        logCrash("onEvents", ex)
      }
    }
  }

  private fun logCrash(where: String?, cause: Throwable) {
    logCrash(name, where, cause, config.logExceptionMessages)
  }
}

/** Keeps the correlation ID in the SLF4J MDC while [block] runs, also when it moves to another thread. */
internal suspend fun <A> withCorrelationId(context: UseCaseContext, block: suspend () -> A): A {
  val correlationId = context[UseCaseContext.CORRELATION_ID] ?: return block()
  val mdc = MDC.getCopyOfContextMap().orEmpty() + ("correlationId" to correlationId)
  return withContext(MDCContext(mdc)) { block() }
}

/** Arrow raises an error by throwing this exception, which is how it differs from a crash. */
@OptIn(DelicateRaiseApi::class)
private fun Throwable.isRaised(): Boolean = this is RaiseCancellationException

/** Tells a step which step of [run] it is inside. */
private class CurrentStep(val run: UseCaseRun, val name: String) : AbstractCoroutineContextElement(CurrentStep) {
  companion object Key : CoroutineContext.Key<CurrentStep>
}

/**
 * Runs [block] with [element] in its coroutine context. `withContext` would also give it a job of its own. That loses
 * the value of a step that finishes while the use case is being cancelled, and with it the step's undo.
 */
private suspend fun <A> withElement(element: CoroutineContext.Element, block: suspend () -> A): A =
  suspendCoroutineUninterceptedOrReturn { caller ->
    block.startCoroutineUninterceptedOrReturn(ContinuationWithElement(caller, element))
  }

/** Coroutines follow the frames to restore thread-local values such as the MDC, so this can't be a plain [Continuation]. */
private class ContinuationWithElement<A>(private val caller: Continuation<A>, element: CoroutineContext.Element) :
  Continuation<A> by caller, CoroutineStackFrame {
  override val context: CoroutineContext = caller.context + element
  override val callerFrame: CoroutineStackFrame? get() = caller as? CoroutineStackFrame
  override fun getStackTraceElement(): StackTraceElement? = null
}

/** A list that steps running at the same time can add to. */
internal class SharedList<T> {
  private val items = mutableListOf<T>()

  fun add(item: T) {
    val _ = synchronized(items) { items.add(item) }
  }

  fun snapshot(): List<T> = synchronized(items) { items.toList() }

  fun drain(): List<T> = synchronized(items) { items.toList().also { items.clear() } }
}

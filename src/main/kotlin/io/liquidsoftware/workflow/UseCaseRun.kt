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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

/** Starts the name of the step that an undo is recorded as. */
private const val UNDO = "undo "

/** Everything one invocation of a use case collects, and the code that ends it. */
internal class UseCaseRun(private val name: String, val config: UseCaseConfig, val context: UseCaseContext) {
  val fields = SharedList<Pair<String, Any?>>()

  private val steps = SharedList<StepRun>()
  private val events = SharedList<InAttempt<Event>>()
  private val undos = SharedList<InAttempt<suspend () -> Unit>>()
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

  suspend fun <A> record(step: String, parent: String?, block: suspend () -> A): A {
    val startedAt = Instant.now()
    val mark = TimeSource.Monotonic.markNow()
    var outcome = Outcome.Succeeded
    var failure: Failure<Any?>? = null
    var thrown: Throwable? = null
    try {
      return block().also { value ->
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
   * [record] to see. The result is `null` when time ran out.
   */
  private suspend fun recordApart(step: String, timeout: Duration?, block: suspend (Raise<Any?>) -> Any?): Either<Any?, Any?>? {
    val work: suspend () -> Either<Any?, Any?> = {
      record(step, parent = null) {
        // The inner scope keeps a step that cancels its own job from ending the caller unreported.
        coroutineScope { either { block(this).also { if (it is Either.Left<*>) raise(it.value) } } }
      }
    }
    return if (timeout == null) work() else withTimeoutOrNull(timeout) { work() }
  }

  /** Runs every block at once and fails with the first failure in their order. */
  suspend fun <A> inParallel(
    blocks: List<suspend () -> A>,
    policy: ParallelErrorPolicy,
    concurrency: Int = Int.MAX_VALUE,
  ): List<A> {
    val slots = Semaphore(concurrency)
    val failures = SharedList<Throwable>()
    var thrown: Throwable? = null
    try {
      val results = coroutineScope {
        // Failures travel as values, because an exception would cancel the other blocks. The inner scope makes a block
        // that cancels its own job fail, or its result would just be missing.
        val jobs = blocks.map { block ->
          async {
            slots.withPermit {
              if (policy == ParallelErrorPolicy.FailFast && failures.snapshot().isNotEmpty()) awaitCancellation() // Its turn came too late.
              runCatching { coroutineScope { block() } }
                .onFailure { if (isActive || it !is CancellationException) failures.add(it) }
            }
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

  suspend fun emit(event: Event) = events.add(InAttempt(currentAttempt(), event))

  suspend fun undoLater(step: String, undo: suspend (Raise<Any?>) -> Any?) {
    undos.add(InAttempt(currentAttempt()) {
      try {
        when (val result = recordApart(UNDO + step, config.undoTimeout, undo)) {
          null -> log.error("UseCase undo timed out name={} step={}", name, step)
          is Either.Left ->
            log.error("UseCase undo raised an error name={} step={} errorType={}", name, step, Failure.Raised(result.value).typeName)
          is Either.Right -> Unit
        }
      } catch (failure: Throwable) {
        logCrash(UNDO + step, failure)
      }
    })
  }

  suspend fun <A> undoOnFailure(block: suspend () -> A): A {
    val attempt = Attempt(this, outer = currentAttempt())
    try {
      return withElement(attempt, block).also { if (it is Either.Left<*>) takeBack(attempt) }
    } catch (failure: Throwable) {
      takeBack(attempt)
      throw failure
    }
  }

  private suspend fun takeBack(attempt: Attempt) {
    val _ = events.take { it.isPartOf(attempt) }
    undoAll(attempt)
  }

  fun launch(step: String, timeout: Duration?, block: suspend (Raise<Any?>) -> Any?) {
    val _ = launched.launch {
      val result = try {
        recordApart(step, timeout, block)
      } catch (failure: Throwable) {
        if (!isActive && failure is CancellationException) throw failure
        logCrash(step, failure)
        null
      }
      if (result !is Either.Right) launchedFailures.add(step)
    }
  }

  private suspend fun currentAttempt(): Attempt? = currentCoroutineContext()[Attempt]?.takeIf { it.run === this }

  // A step inside another one ends first and keeps the blame.
  private fun stepBehind(failure: Throwable?): String? = steps.snapshot().firstOrNull { it.endedBy(failure) }?.name

  // Parallel and launched steps are cancelled one by one, without an exception that reaches the body.
  private fun List<StepRun>.lastCancelled(): String? =
    lastOrNull { it.outcome == Outcome.Cancelled && !it.name.startsWith(UNDO) }?.name

  // Undos get an attempt of their own, so that a block around this one doesn't take back the events they emit.
  private suspend fun undoAll(attempt: Attempt? = null) = withContext(NonCancellable + Attempt(this, outer = null)) {
    undos.take { attempt == null || it.isPartOf(attempt) }.asReversed().forEach { it.value() }
  }

  private fun finish(outcome: Outcome, failure: Failure<Any?>?) {
    val ran = steps.snapshot()
    ran.filter { it.failure == null && it.endedBy(stoppedBy) }.forEach { it.failure = failure }
    val summary = UseCaseSummary(
      useCaseName = name,
      outcome = outcome,
      duration = started.elapsedNow(),
      steps = ran,
      stoppedAt = stepBehind(stoppedBy) ?: if (outcome == Outcome.Cancelled) ran.lastCancelled() else null,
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
    val emitted = events.snapshot().map { it.value }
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

/** One [UseCaseRun.undoOnFailure] block of [run], possibly inside an [outer] one. Its coroutine context holds it. */
private class Attempt(val run: UseCaseRun, val outer: Attempt?) : AbstractCoroutineContextElement(Attempt) {
  companion object Key : CoroutineContext.Key<Attempt>
}

/** An event or an undo, and the innermost [Attempt] it came from. */
private class InAttempt<T>(val attempt: Attempt?, val value: T) {
  fun isPartOf(other: Attempt): Boolean = generateSequence(attempt) { it.outer }.any { it === other }
}

/**
 * Runs [block] with [element] in its coroutine context. `withContext` would also give the block a job of its own. When
 * the use case is cancelled, that job hides an exception that the block throws while it cleans up.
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

  /** Removes the items that match, and returns them. */
  fun take(matches: (T) -> Boolean): List<T> = synchronized(items) {
    items.filter(matches).also { val _ = items.removeAll(matches) }
  }
}

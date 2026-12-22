@file:MustUseReturnValues

package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.DelicateRaiseApi
import arrow.core.raise.Raise
import arrow.core.raise.RaiseCancellationException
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
import java.util.IdentityHashMap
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
  private val stepsBehind = IdentityHashMap<Throwable, String>()
  private val started = TimeSource.Monotonic.markNow()
  private lateinit var launched: CoroutineScope
  private var failedStep: String? = null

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
                failedStep = stepBehind(failure)
                // Once cancelled, this scope throws its own exception and drops what the body threw while cleaning up.
                if (!isActive && failure !is CancellationException) logCrash(failedStep, failure)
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
      logCrash(failedStep, fatal)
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
          logCrash(failedStep, failure.cause)
          finish(Outcome.Crashed, failure)
        }
      }
    }
    return result
  }

  suspend fun <A> record(step: String, block: suspend () -> A): A {
    val startedAt = Instant.now()
    val mark = TimeSource.Monotonic.markNow()
    var outcome = Outcome.Succeeded
    try {
      return block()
    } catch (failure: Throwable) {
      outcome = when {
        !currentCoroutineContext().isActive -> Outcome.Cancelled
        failure.isRaised() -> Outcome.Failed
        else -> Outcome.Crashed
      }
      // A step inside another one sees the failure first and keeps the blame.
      val _ = synchronized(stepsBehind) { stepsBehind.putIfAbsent(failure, step) }
      throw failure
    } finally {
      steps.add(StepRun(step, outcome, startedAt, mark.elapsedNow()))
    }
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

  fun undoLater(step: String, undo: suspend () -> Unit) {
    undos.add {
      try {
        record("undo $step", undo)
      } catch (failure: Throwable) {
        if (failure.isRaised()) log.error("UseCase undo raised an error name={} step={}", name, step)
        else logCrash("undo $step", failure)
      }
    }
  }

  fun launch(step: String, timeout: Duration?, block: suspend () -> Unit) {
    val _ = launched.launch {
      // The inner scope keeps a step that cancels its own job from ending this coroutine unreported.
      val work: suspend () -> Unit = { record(step) { coroutineScope { block() } } }
      val finished = try {
        if (timeout == null) work() else withTimeoutOrNull(timeout) { work() }
      } catch (failure: Throwable) {
        if (!isActive && failure is CancellationException) throw failure
        if (!failure.isRaised()) logCrash(step, failure)
        null
      }
      if (finished == null) launchedFailures.add(step)
    }
  }

  // Coroutines can rethrow a copy of an exception, with the original as its cause.
  private fun stepBehind(failure: Throwable): String? =
    synchronized(stepsBehind) { stepsBehind[failure] ?: failure.cause?.let { stepsBehind[it] } }

  private suspend fun undoAll() = withContext(NonCancellable) {
    undos.drain().asReversed().forEach { undo -> undo() }
  }

  private fun finish(outcome: Outcome, failure: Failure<Any?>?) {
    val ran = steps.snapshot()
    val summary = UseCaseSummary(
      useCaseName = name,
      outcome = outcome,
      duration = started.elapsedNow(),
      steps = ran,
      // Parallel and launched steps are cancelled one by one, without an exception that reaches the body.
      stoppedAt = failedStep ?: if (outcome == Outcome.Cancelled) ran.lastOrNull { it.outcome == outcome }?.name else null,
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

/** A list that steps running at the same time can add to. */
internal class SharedList<T> {
  private val items = mutableListOf<T>()

  fun add(item: T) {
    val _ = synchronized(items) { items.add(item) }
  }

  fun snapshot(): List<T> = synchronized(items) { items.toList() }

  fun drain(): List<T> = synchronized(items) { items.toList().also { items.clear() } }
}

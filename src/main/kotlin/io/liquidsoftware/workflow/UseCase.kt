@file:MustUseReturnValues

package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.MDC
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A callable application use case: public input [I] in, `Either` of public error [E] or output [O] out.
 */
public fun interface UseCase<in I, out E, out O> {
  /** Runs the use case with request metadata such as a correlation ID. */
  public suspend operator fun invoke(input: I, context: WorkflowContext): Either<E, O>

  /** Runs the use case with an empty [WorkflowContext]. */
  public suspend operator fun invoke(input: I): Either<E, O> = invoke(input, WorkflowContext())
}

/**
 * Builds a use case whose steps raise errors of type [E], and that returns each failure as a
 * [Failure] of [E].
 *
 * ```kotlin
 * val placeOrder: UseCase<PlaceOrder, Failure<OrderError>, OrderDto> =
 *   useCase("PlaceOrder") {
 *     startWith { command -> OrderDraft(command.id, command.items) }
 *       .then(validateOrder)
 *       .then(priceOrder)
 *       .result { order -> order.toDto() }
 *   }
 * ```
 *
 * @param name Stable operational name used in logs and summaries. Do not include user or request data.
 * @param config Logging and summary settings, usually one [UseCaseConfig] shared by the application.
 */
public fun <I, E, O> useCase(
  name: String,
  config: UseCaseConfig = UseCaseConfig.Default,
  configure: UseCaseBuilder<I, E>.() -> UseCaseDefinition<I, E, *, O>,
): UseCase<I, Failure<E>, O> = useCase(name, { it }, config, configure)

/**
 * Builds a use case whose steps raise errors of type [E], and that maps each [Failure] to the
 * application's public error type [R].
 *
 * The error type of the steps is inferred from [errors], which should be total and non-throwing:
 *
 * ```kotlin
 * fun toApiError(failure: Failure<OrderError>): ApiError = when (failure) {
 *   is Failure.Raised -> when (val error = failure.error) { ... }
 *   is Failure.Unexpected -> ApiError.Internal
 * }
 *
 * val placeOrder = useCase("PlaceOrder", errors = ::toApiError) { ... }
 * ```
 *
 * @param name Stable operational name used in logs and summaries. Do not include user or request data.
 * @param config Logging and summary settings, usually one [UseCaseConfig] shared by the application.
 */
public fun <I, E, R, O> useCase(
  name: String,
  errors: (Failure<E>) -> R,
  config: UseCaseConfig = UseCaseConfig.Default,
  configure: UseCaseBuilder<I, E>.() -> UseCaseDefinition<I, E, *, O>,
): UseCase<I, R, O> {
  val definition = UseCaseBuilder<I, E>().configure()
  return UseCaseRunner(name, errors, config, definition)
}

/**
 * Receiver of the `useCase { ... }` block. Start the pipeline with [startWith].
 */
@WorkflowDsl
public class UseCaseBuilder<I, E> internal constructor() {
  /**
   * Converts public input into the first workflow state. The block is an Arrow [Raise] for [E], so
   * validate with `ensure` or `ensureNotNull`. Non-fatal exceptions, including a local
   * `withTimeout` expiring, become [Failure.Unexpected]. Caller cancellation propagates.
   * Returning an `Either` instead of calling `bind()` on it fails with a [WorkflowCompositionException].
   */
  public fun <S> startWith(block: suspend Raise<E>.(input: I) -> S): Pipeline<I, E, S> {
    val start: suspend Raise<Failure<Any?>>.(Any?) -> Any? = { input ->
      @Suppress("UNCHECKED_CAST")
      val state = RaisedErrors<E>(this).block(input as I)
      if (state is Either<*, *>) throw WorkflowCompositionException("startWith returned an Either. Call .bind() on it.")
      state
    }
    return Pipeline(start, emptyList())
  }
}

/**
 * Starts a reusable sequence of steps that takes state [S] and raises [E]. Add steps to it like any
 * pipeline, and append it to a use case's pipeline with `then`. It needs no `result`.
 *
 * ```kotlin
 * val fulfilOrder: Pipeline<PaidOrder, OrderError, Shipment> =
 *   pipeline<PaidOrder, OrderError>()
 *     .then(reserveInventory)
 *     .then(shipOrder)
 * ```
 */
public fun <S, E> pipeline(): Pipeline<S, E, S> = Pipeline({ it }, emptyList())

/**
 * An immutable, typed chain of workflow steps whose current state type is [S].
 *
 * Every method returns a new pipeline, so a step whose input does not accept [S] is a compile error.
 * Finish with [result].
 */
public class Pipeline<I, E, S> internal constructor(
  internal val start: suspend Raise<Failure<Any?>>.(Any?) -> Any?,
  internal val steps: List<PipelineStep>,
) {
  private fun <N> add(step: PipelineStep): Pipeline<I, E, N> = Pipeline(start, steps + step)

  /** Runs [workflow] on the current state; its output becomes the new state. */
  public fun <O> then(workflow: Workflow<S, O, E>): Pipeline<I, E, O> = add(SequentialStep(workflow))

  /**
   * Runs [step] on the current state; its output becomes the new state. The block is a
   * [WorkflowStepScope], so it can fail with `ensure` or `raise`, call functions that declare
   * `context(_: Raise<...>)`, and `emit` events.
   *
   * ```kotlin
   * .then("capture-payment") { order -> payments.capture(order) }
   * ```
   *
   * @param id Stable identifier used in execution history, logs, and summaries.
   */
  public fun <O> then(id: String, step: suspend WorkflowStepScope<E>.(state: S) -> O): Pipeline<I, E, O> =
    then(workflow(id, step))

  /**
   * Checks the current state and passes it on unchanged, such as an authorization check. Fail with
   * `ensure` or `raise`.
   *
   * @param id Stable identifier used in execution history, logs, and summaries.
   */
  public fun guard(id: String, check: suspend WorkflowStepScope<E>.(state: S) -> Unit): Pipeline<I, E, S> =
    then(io.liquidsoftware.workflow.guard(id, check))

  /**
   * Runs [workflow] only when [predicate] matches the current state. Because the step may be
   * skipped, it must keep the state type. The predicate's receiver gives access to the events and
   * context so far.
   */
  public fun thenIf(
    workflow: Workflow<S, S, E>,
    predicate: WorkflowResult<S>.(state: S) -> Boolean,
  ): Pipeline<I, E, S> {
    @Suppress("UNCHECKED_CAST")
    val untyped = predicate as WorkflowResult<Any?>.(Any?) -> Boolean
    return add(ConditionalStep(workflow, untyped))
  }

  /**
   * Runs [ifTrue] when [predicate] matches the current state, and [ifFalse] otherwise. Both produce
   * the same next state type, and whichever runs is recorded under its own id. The predicate's
   * receiver gives access to the events and context so far.
   *
   * ```kotlin
   * .branch(ifTrue = expressShipping, ifFalse = standardShipping) { order -> order.expedited }
   * ```
   */
  public fun <N> branch(
    ifTrue: Workflow<S, N, E>,
    ifFalse: Workflow<S, N, E>,
    predicate: WorkflowResult<S>.(state: S) -> Boolean,
  ): Pipeline<I, E, N> {
    @Suppress("UNCHECKED_CAST")
    val untyped = predicate as WorkflowResult<Any?>.(Any?) -> Boolean
    return add(BranchStep(ifTrue, ifFalse, untyped))
  }

  /**
   * Runs [workflow] on part of the current state and puts its output back. [input] picks what the
   * step needs; [merge] receives the current state as its receiver and the step's output, and
   * returns the next state. The step keeps its own id in execution history.
   *
   * ```kotlin
   * .then(reserveInventory, input = { it.order }) { reservation -> copy(reservation = reservation) }
   * ```
   */
  public fun <A, O, N> then(
    workflow: Workflow<A, O, E>,
    input: (state: S) -> A,
    merge: S.(output: O) -> N,
  ): Pipeline<I, E, N> = then(Workflow<S, N, E>(workflow.id) { state -> state.merge(runInside(workflow, input(state))) })

  /**
   * Appends the steps of a reusable [pipeline], built with [io.liquidsoftware.workflow.pipeline],
   * as if they were written here. Each of its steps keeps its own id in execution history.
   *
   * ```kotlin
   * val fulfilOrder = pipeline<PaidOrder, OrderError>().then(reserveInventory).then(shipOrder)
   *
   * startWith { ... }.then(capturePayment).then(fulfilOrder).result { ... }
   * ```
   */
  public fun <N> then(pipeline: Pipeline<in S, out E, N>): Pipeline<I, E, N> =
    Pipeline(start, steps + StartStep(pipeline.start) + pipeline.steps)

  /**
   * Runs side-effect [workflows] concurrently on the current state and keeps that state. Their
   * outputs are ignored; their events are merged.
   */
  public fun parallel(
    vararg workflows: Workflow<S, Any?, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Pipeline<I, E, S> = add(ParallelSideEffectStep(workflows.toList(), policy))

  /**
   * Starts a side-effect [workflow] that later steps don't wait for. Its events and failures are
   * merged at the next [awaitLaunched], or when the pipeline finishes; the use case returns only
   * after it finishes, even when a later step fails. A failure, [timeout] or self-cancellation
   * of the launched step produces a [LaunchedFailureEvent] and leaves the main outcome intact.
   * Cancelling the caller still cancels the work. Without a [timeout], the config's
   * [UseCaseConfigBuilder.launchTimeout] applies.
   */
  public fun thenLaunch(workflow: Workflow<S, Any?, E>, timeout: Duration? = null): Pipeline<I, E, S> =
    add(LaunchStep(workflow, timeout))

  /** Waits for launched side effects, merges their events, and records their failures. */
  public fun awaitLaunched(): Pipeline<I, E, S> = add(AwaitLaunchedStep)

  /** Runs 2 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, policy = policy, merge = merge))

  /** Runs 3 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, T3, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    c: Workflow<S, T3, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2, T3) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, c, policy = policy, merge = merge))

  /** Runs 4 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, T3, T4, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    c: Workflow<S, T3, E>,
    d: Workflow<S, T4, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2, T3, T4) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, c, d, policy = policy, merge = merge))

  /** Runs 5 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, T3, T4, T5, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    c: Workflow<S, T3, E>,
    d: Workflow<S, T4, E>,
    e: Workflow<S, T5, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2, T3, T4, T5) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, c, d, e, policy = policy, merge = merge))

  /** Runs 6 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, T3, T4, T5, T6, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    c: Workflow<S, T3, E>,
    d: Workflow<S, T4, E>,
    e: Workflow<S, T5, E>,
    f: Workflow<S, T6, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2, T3, T4, T5, T6) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, c, d, e, f, policy = policy, merge = merge))

  /** Runs 7 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, T3, T4, T5, T6, T7, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    c: Workflow<S, T3, E>,
    d: Workflow<S, T4, E>,
    e: Workflow<S, T5, E>,
    f: Workflow<S, T6, E>,
    g: Workflow<S, T7, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2, T3, T4, T5, T6, T7) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, c, d, e, f, g, policy = policy, merge = merge))

  /** Runs 8 workflows concurrently on the current state and merges their outputs into the next state. The current state is the receiver of [merge]. */
  public fun <T1, T2, T3, T4, T5, T6, T7, T8, R> parallelJoin(
    a: Workflow<S, T1, E>,
    b: Workflow<S, T2, E>,
    c: Workflow<S, T3, E>,
    d: Workflow<S, T4, E>,
    e: Workflow<S, T5, E>,
    f: Workflow<S, T6, E>,
    g: Workflow<S, T7, E>,
    h: Workflow<S, T8, E>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    merge: S.(T1, T2, T3, T4, T5, T6, T7, T8) -> R,
  ): Pipeline<I, E, R> = then(io.liquidsoftware.workflow.parallelJoin(a, b, c, d, e, f, g, h, policy = policy, merge = merge))

  /**
   * Projects the final state into the public output. The block is an Arrow [Raise], and its
   * receiver also exposes the events and context collected by the pipeline. A timeout started
   * inside this block becomes [Failure.Unexpected]. Caller cancellation propagates.
   */
  public fun <O> result(project: suspend ResultScope<S, E>.(state: S) -> O): UseCaseDefinition<I, E, S, O> =
    UseCaseDefinition(this, project, UseCaseLogging())
}

/**
 * Receiver of [Pipeline.result]: an Arrow [Raise] for [E] with access to the use case's events and
 * context.
 */
@WorkflowDsl
public class ResultScope<out S, in E> internal constructor(
  raise: Raise<E>,
  /** The final state, events, and context of the pipeline. */
  public val result: WorkflowResult<S>,
) : Raise<E> by raise {
  /** Every event emitted by the pipeline, in order. */
  public val events: List<Event> get() = result.events

  /** The final context. */
  public val context: WorkflowContext get() = result.context

  /**
   * Returns the last event of type [T]. A missing event means the use case was assembled wrongly, so
   * the use case fails with [Failure.Unexpected] caused by a [WorkflowCompositionException].
   */
  public inline fun <reified T : Event> requireEvent(): T =
    events.lastEvent<T>() ?: throw WorkflowCompositionException("Expected event ${T::class.simpleName} was not emitted")
}

/**
 * A complete use case definition. Optionally add [logging] fields.
 */
public class UseCaseDefinition<I, E, S, O> internal constructor(
  internal val pipeline: Pipeline<I, E, S>,
  internal val project: suspend ResultScope<S, E>.(S) -> O,
  internal val logging: UseCaseLogging<Failure<E>, S>,
) {
  /**
   * Adds explicit fields to the debug "finished" log line. Fields are only collected when debug
   * logging is enabled, and a failure while collecting them never changes the use case result.
   */
  public fun logging(configure: UseCaseLoggingBuilder<Failure<E>, S>.() -> Unit): UseCaseDefinition<I, E, S, O> =
    UseCaseDefinition(pipeline, project, UseCaseLoggingBuilder(logging).apply(configure).build())
}

/**
 * Emitted when a launched side effect fails or times out.
 */
public data class LaunchedFailureEvent(
  val workflowId: String,
  val message: String,
) : Event

// ---------------------------------------------------------------------------------------------
// Execution
// ---------------------------------------------------------------------------------------------

/** Mutable state of one use case run. Steps run one at a time, so it needs no locking. */
internal class PipelineRun(
  val coroutineScope: CoroutineScope,
  val recorder: ExecutionRecorder,
  var context: WorkflowContext,
  val launchTimeout: Duration?,
  /** Reports an exception in launched work, which the use case's outcome doesn't show. */
  val onLaunchedCrash: (stepId: String, cause: Throwable) -> Unit,
) {
  val events = mutableListOf<Event>()
  val launched = mutableListOf<LaunchedJob>()

  fun absorb(result: WorkflowResult<*>) {
    events += result.events
  }

  fun snapshot(state: Any?): WorkflowResult<Any?> = WorkflowResult(state, events.toList(), context)
}

internal class LaunchedJob(
  val workflowId: String,
  val deferred: Deferred<Either<Failure<Any?>, WorkflowResult<Any?>>>,
)

internal interface PipelineStep {
  suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any?
}

@Suppress("UNCHECKED_CAST")
private fun Workflow<*, *, *>.untyped(): Workflow<Any?, Any?, Any?> = this as Workflow<Any?, Any?, Any?>

private class SequentialStep(workflow: Workflow<*, *, *>) : PipelineStep {
  private val workflow = workflow.untyped()

  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    val result = workflow.runStep(state, run.context, run.recorder, run::absorb).bind()
    run.absorb(result)
    return result.state
  }
}

private class ConditionalStep(
  workflow: Workflow<*, *, *>,
  private val predicate: WorkflowResult<Any?>.(Any?) -> Boolean,
) : PipelineStep {
  private val workflow = workflow.untyped()

  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    val matches = catchingExceptions { run.snapshot(state).predicate(state) }
    if (!matches) return state
    val result = workflow.runStep(state, run.context, run.recorder, run::absorb).bind()
    run.absorb(result)
    return result.state
  }
}

private class BranchStep(
  ifTrue: Workflow<*, *, *>,
  ifFalse: Workflow<*, *, *>,
  private val predicate: WorkflowResult<Any?>.(Any?) -> Boolean,
) : PipelineStep {
  private val ifTrue = ifTrue.untyped()
  private val ifFalse = ifFalse.untyped()

  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    val matches = catchingExceptions { run.snapshot(state).predicate(state) }
    val result = (if (matches) ifTrue else ifFalse).runStep(state, run.context, run.recorder, run::absorb).bind()
    run.absorb(result)
    return result.state
  }
}

/** Run startWith or result with the same local timeout semantics as a named step. */
private suspend inline fun <A> Raise<Failure<Any?>>.runBoundary(block: () -> A): A =
  try {
    catchingExceptions(block)
  } catch (timeout: TimeoutCancellationException) {
    // An enclosing deadline cancels this coroutine. A timeout inside the block leaves it active.
    currentCoroutineContext().ensureActive()
    raise(Failure.Unexpected(timeout))
  }

/** Runs the start of an appended pipeline, which converts its input into its first state. */
private class StartStep(private val start: suspend Raise<Failure<Any?>>.(Any?) -> Any?) : PipelineStep {
  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? =
    runBoundary { start(state) }
}

private class ParallelSideEffectStep(
  workflows: List<Workflow<*, *, *>>,
  private val policy: ParallelErrorPolicy,
) : PipelineStep {
  private val workflows = workflows.map { it.untyped() }

  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    val _ = runBranches(workflows, state, run.context, run.recorder, policy, run::absorb).bind()
    return state
  }
}

private class LaunchStep(
  workflow: Workflow<*, *, *>,
  private val timeout: Duration?,
) : PipelineStep {
  // Keep the launched step's own cancellation inside runStep so it can record the failure.
  // Cancellation of the caller still reaches both scopes.
  private val workflow = workflow.untyped().let { original ->
    Workflow<Any?, Any?, Any?>(original.id) { input ->
      coroutineScope { runInside(original, input) }
    }
  }

  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    val context = run.context
    val recorder = run.recorder.forLaunched()
    val limit = timeout ?: run.launchTimeout
    val deferred = run.coroutineScope.async {
      if (limit == null) {
        workflow.runStep(state, context, recorder).reportingCrash(run)
      } else {
        val startTime = Instant.now()
        withTimeoutOrNull(limit) { workflow.runStep(state, context, recorder).reportingCrash(run) }
          ?: timedOut(startTime, limit, recorder)
      }
    }
    run.launched += LaunchedJob(workflow.id, deferred)
    return state
  }

  private fun <A> Either<Failure<Any?>, A>.reportingCrash(run: PipelineRun): Either<Failure<Any?>, A> = onLeft { failure ->
    if (failure is Failure.Unexpected) run.onLaunchedCrash(workflow.id, failure.cause)
  }

  /** Records the timed-out run, which was cancelled before it could record itself. */
  private fun timedOut(startTime: Instant, timeout: Duration, recorder: ExecutionRecorder): Either<Failure<Nothing>, Nothing> {
    val error = Failure.Unexpected(LaunchTimeoutException("thenLaunch timeout: ${workflow.id}"))
    val execution = WorkflowExecution(
      workflowName = workflow.id,
      workflowId = workflow.id,
      startTime = startTime,
      endTime = startTime.plusNanos(timeout.inWholeNanoseconds),
      duration = timeout,
      succeeded = false,
    )
    recorder.record(execution, error)
    return Either.Left(error)
  }
}

private data object AwaitLaunchedStep : PipelineStep {
  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    drainLaunched(run)
    return state
  }
}

@Suppress("DEPRECATION") // LAUNCHED_FAILURES is kept populated until it is removed.
private suspend fun drainLaunched(run: PipelineRun) {
  if (run.launched.isEmpty()) return
  val pending = run.launched.toList()
  run.launched.clear()
  val outcomes = pending.map { it.deferred }.awaitAll()
  val failures = mutableListOf<String>()
  pending.zip(outcomes).forEach { (job, outcome) ->
    when (outcome) {
      is Either.Right -> run.absorb(outcome.value)
      is Either.Left -> {
        val message = outcome.value.describe()
        run.events += LaunchedFailureEvent(job.workflowId, message)
        failures += "thenLaunch failure ${job.workflowId} ($message)"
      }
    }
  }
  if (failures.isNotEmpty()) {
    val previous = run.context[WorkflowContext.LAUNCHED_FAILURES].orEmpty()
    run.context = run.context.with(WorkflowContext.LAUNCHED_FAILURES, previous + failures)
  }
}

/** A launched side effect ran past its timeout. */
private class LaunchTimeoutException(message: String) : RuntimeException(message)

/** A description of a launched failure that carries no user data. */
private fun Failure<*>.describe(): String = when (this) {
  is Failure.Raised -> error?.let { it::class.simpleName } ?: "null"
  is Failure.Unexpected -> if (cause is LaunchTimeoutException) cause.message.orEmpty() else "An exception occurred"
}

/** The SLF4J MDC key that holds [WorkflowContext.CORRELATION_ID] while a use case runs. */
private const val MDC_CORRELATION_ID = "correlationId"

internal class UseCaseRunner<I, E, R, S, O>(
  private val name: String,
  private val errors: (Failure<E>) -> R,
  private val config: UseCaseConfig,
  private val definition: UseCaseDefinition<I, E, S, O>,
) : UseCase<I, R, O> {

  override suspend fun invoke(input: I, context: WorkflowContext): Either<R, O> {
    val correlationId = context[WorkflowContext.CORRELATION_ID] ?: return runPipeline(input, context)
    val mdc = MDC.getCopyOfContextMap().orEmpty() + (MDC_CORRELATION_ID to correlationId)
    return withContext(MDCContext(mdc)) { runPipeline(input, context) }
  }

  private suspend fun runPipeline(input: I, context: WorkflowContext): Either<R, O> {
    val mark = TimeSource.Monotonic.markNow()
    logUseCaseStarted(name)
    val recorder = ExecutionRecorder()
    var finalResult: WorkflowResult<Any?>? = null
    var runState: PipelineRun? = null

    val outcome: Either<Failure<Any?>, O> = coroutineScope {
      val pipelineRun = PipelineRun(this, recorder, context, config.launchTimeout) { stepId, cause ->
        logUseCaseCrash(config, name, stepId, cause)
      }.also { runState = it }
      either {
        val pipeline = definition.pipeline
        var state = runBoundary { pipeline.start(this, input) }
        for (step in pipeline.steps) {
          state = with(step) { execute(state, pipelineRun) }
        }
        drainLaunched(pipelineRun)
        val result = pipelineRun.snapshot(state)
        finalResult = result
        @Suppress("UNCHECKED_CAST")
        val typed = result as WorkflowResult<S>
        runBoundary { definition.project(ResultScope(RaisedErrors(this), typed), typed.state) }
      }
    }

    // On failure, report what the run had collected: launched work has finished by now (the
    // coroutine scope waited for it), so merging it does not suspend.
    val summaryResult = finalResult ?: runState?.let { run ->
      drainLaunched(run)
      run.snapshot(null)
    }
    val summary = buildSummary(name, outcome, summaryResult, recorder, context, mark.elapsedNow())
    outcome.onLeft { failure ->
      if (failure is Failure.Unexpected) logUseCaseCrash(config, name, summary.rootError?.workflowId, failure.cause)
    }

    @Suppress("UNCHECKED_CAST")
    val failure = outcome as Either<Failure<E>, O>
    val mapped: Either<R, O> = try {
      failure.mapLeft(errors)
    } catch (ex: Throwable) {
      logUseCaseFinished(config, summary)
      notifySummaryListeners(config, summary)
      throw ex
    }

    logUseCaseFinished(config, summary) {
      @Suppress("UNCHECKED_CAST")
      definition.logging.fieldsFor(name, finalResult as WorkflowResult<S>?, failure)
    }
    notifySummaryListeners(config, summary)
    return mapped
  }
}

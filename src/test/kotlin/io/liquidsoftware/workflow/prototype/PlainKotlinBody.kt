package io.liquidsoftware.workflow.prototype

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.ExecutionRecorder
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.ParallelErrorPolicy
import io.liquidsoftware.workflow.Pipeline
import io.liquidsoftware.workflow.PipelineRun
import io.liquidsoftware.workflow.PipelineStep
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.UseCaseConfig
import io.liquidsoftware.workflow.UseCaseRunner
import io.liquidsoftware.workflow.Workflow
import io.liquidsoftware.workflow.WorkflowContext
import io.liquidsoftware.workflow.WorkflowDsl
import io.liquidsoftware.workflow.WorkflowStepScope
import io.liquidsoftware.workflow.catchingExceptions
import io.liquidsoftware.workflow.pipeline
import io.liquidsoftware.workflow.runStep
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import kotlin.time.Duration

// PROTOTYPE, not library API. The use case body is ordinary Kotlin, and `step` names the parts worth seeing in a
// summary. It runs on the library's existing runner, so error mapping, summaries, logs and launched work are the
// library's own. It lives in its own package because a second `useCase(name) { }` overload next to the library's makes
// every existing `startWith` call ambiguous.
//
// Not finished: calling `step` from your own `async { }` is not thread-safe yet, `parallel` stops at three blocks, and
// `.logging { }` has no equivalent.

/** Builds a use case from a block that takes the input and returns the output. */
public fun <I, E, O> useCase(
  name: String,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend UseCaseScope<E>.(input: I) -> O,
): UseCase<I, Failure<E>, O> = useCase(name, { it }, config, body)

/** As above, and maps each [Failure] to the application's public error type [R]. */
public fun <I, E, R, O> useCase(
  name: String,
  errors: (Failure<E>) -> R,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend UseCaseScope<E>.(input: I) -> O,
): UseCase<I, R, O> {
  val pipeline = Pipeline<I, E, O>({ it }, listOf(BodyStep(body)))
  return UseCaseRunner(name, errors, config, pipeline.result { it })
}

@WorkflowDsl
public class UseCaseScope<in E> internal constructor(
  private val failures: Raise<Failure<Any?>>,
  private val run: PipelineRun,
  private val recorder: ExecutionRecorder,
  private val undos: MutableList<Workflow<Unit, Unit, Nothing>>,
) : Raise<E> {
  override fun raise(r: E): Nothing = failures.raise(Failure.Raised(r))

  public val context: WorkflowContext get() = run.context
  public val events: List<Event> get() = run.events.toList()
  public fun emit(event: Event) { run.events += event }

  /**
   * Runs [block] as a named step and returns its value. If the use case fails later, for any reason, [undo] runs with
   * that value. Undos run in reverse order and appear in the summary as `undo <id>`.
   */
  public suspend fun <A> step(
    id: String,
    undo: (suspend (A) -> Unit)? = null,
    block: suspend WorkflowStepScope<E>.() -> A,
  ): A {
    val value = Workflow<Unit, A, E>(id) { block() }.invoke(Unit)
    if (undo != null) undos.add(Workflow<Unit, Unit, Nothing>("undo $id") { undo(value) })
    return value
  }

  /** Runs a reusable step like a function: `val paid = chargeCard(order)`. */
  public suspend operator fun <I, O> Workflow<I, O, E>.invoke(input: I): O {
    val result = with(failures) { runStep(input, run.context, recorder, run::absorb).bind() }
    run.absorb(result)
    return result.state
  }

  /** Starts background work the outcome does not depend on. The use case still waits for it before returning. */
  public suspend fun launch(id: String, timeout: Duration? = null, block: suspend WorkflowStepScope<E>.() -> Unit) {
    val step = pipeline<Unit, E>().thenLaunch(Workflow(id) { block() }, timeout).steps.single()
    val _ = with(step) { failures.execute(Unit, run) }
  }

  /** Runs both blocks at once. Each can hold any number of steps. */
  public suspend fun <A, B> parallel(
    a: suspend UseCaseScope<E>.() -> A,
    b: suspend UseCaseScope<E>.() -> B,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Pair<A, B> = branches(listOf(a, b), policy).let { @Suppress("UNCHECKED_CAST") (it[0] as A to it[1] as B) }

  public suspend fun <A, B, C> parallel(
    a: suspend UseCaseScope<E>.() -> A,
    b: suspend UseCaseScope<E>.() -> B,
    c: suspend UseCaseScope<E>.() -> C,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Triple<A, B, C> = branches(listOf(a, b, c), policy).let { @Suppress("UNCHECKED_CAST") Triple(it[0] as A, it[1] as B, it[2] as C) }

  /** Runs [block] for every item at once, keeping the order of the results. */
  public suspend fun <T, A> parallel(items: Iterable<T>, block: suspend UseCaseScope<E>.(T) -> A): List<A> =
    branches(items.map { item -> { block(item) } }, ParallelErrorPolicy.WaitAll)

  private suspend fun <A> branches(blocks: List<suspend UseCaseScope<E>.() -> A>, policy: ParallelErrorPolicy): List<A> {
    val runs = blocks.map { PipelineRun(run.coroutineScope, recorder.forBranch(), run.context, run.launchTimeout) }
    val outcomes: List<Either<Failure<Any?>, A>?> = coroutineScope {
      val jobs = blocks.mapIndexed { i, block ->
        async { either<Failure<Any?>, A> { catchingExceptions { UseCaseScope<E>(this, runs[i], runs[i].recorder, undos).block() } } }
      }
      if (policy == ParallelErrorPolicy.FailFast) {
        jobs.forEach { job -> launch { if (job.await().isLeft()) jobs.forEach { it.cancel() } } }
      }
      jobs.joinAll()
      jobs.map { if (it.isCancelled) null else it.await() }
    }
    runs.forEach { run.events += it.events; run.launched += it.launched }
    val failed = outcomes.indexOfFirst { it is Either.Left }
    if (failed >= 0) {
      val error = (outcomes[failed] as Either.Left).value
      recorder.attribute(error, runs[failed].recorder.failedStepId(error))
      failures.raise(error)
    }
    return outcomes.map { (it as Either.Right).value }
  }
}

private class BodyStep<I, E, O>(private val body: suspend UseCaseScope<E>.(I) -> O) : PipelineStep {
  @Suppress("UNCHECKED_CAST")
  override suspend fun Raise<Failure<Any?>>.execute(state: Any?, run: PipelineRun): Any? {
    val undos = Collections.synchronizedList(mutableListOf<Workflow<Unit, Unit, Nothing>>())
    try {
      return try {
        catchingExceptions { UseCaseScope<E>(this, run, run.recorder, undos).body(state as I) }
      } catch (timeout: TimeoutCancellationException) { // the body's own withTimeout, not the caller's
        currentCoroutineContext().ensureActive()
        raise(Failure.Unexpected(timeout))
      }
    } catch (failure: Throwable) { // a raised error, an exception, or cancellation
      withContext(NonCancellable) {
        undos.asReversed().toList().forEach { val _ = it.runStep(Unit, run.context, run.recorder.forLaunched()) }
      }
      throw failure
    }
  }
}

@file:MustUseReturnValues

package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.Raise
import kotlin.time.Duration

/**
 * An application use case that callers can run: input [I] in, `Either` an error [E] or an output [O] out. Build one
 * with [useCase]. Callers depend on this type, so a test can stand in a lambda.
 */
public fun interface UseCase<in I, out E, out O> {
  /** Runs the use case with request metadata such as a correlation ID. */
  public suspend operator fun invoke(input: I, context: UseCaseContext): Either<E, O>

  /** Runs the use case with an empty [UseCaseContext]. */
  public suspend operator fun invoke(input: I): Either<E, O> = invoke(input, UseCaseContext())
}

/**
 * Builds a [UseCase] from a block of ordinary Kotlin that takes the input and returns the output. Name the parts
 * worth seeing in logs and summaries with [step][UseCaseScope.step]:
 *
 * ```kotlin
 * val placeOrder = useCase("PlaceOrder") { command: PlaceOrder ->
 *   ensure(command.items.isNotEmpty()) { OrderError.EmptyOrder }
 *   val total = step("price-items") { catalog.price(command.items) }
 *   val chargeId = step("charge-card", undo = { payments.refund(it) }) { payments.charge(command.cardToken, total) }
 *   step("save-order") { orders.save(command.orderId, chargeId) }
 *   OrderDto(command.orderId, total)
 * }
 * ```
 *
 * The block has an Arrow [Raise] in its context, like a domain function that raises errors. So `ensure`, `raise` and
 * `bind` from `arrow.core.raise.context` stop the use case with an error of type [E]. A thrown exception stops it with
 * [Failure.Unexpected].
 *
 * @param name A stable name for logs and summaries. Do not include user or request data.
 * @param config Usually one [UseCaseConfig] shared by the application.
 */
public fun <I, E, O> useCase(
  name: String,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend context(Raise<E>) UseCaseScope.(input: I) -> O,
): UseCase<I, Failure<E>, O> = useCase(name, { it }, config, body)

/**
 * Builds a [UseCase] as above, and turns each [Failure] into the error type [R] its callers see.
 *
 * ```kotlin
 * val placeOrder = useCase("PlaceOrder", errors = ::toApiError) { command: PlaceOrder -> ... }
 * ```
 *
 * @param errors Maps every failure. It should not throw.
 */
public fun <I, E, R, O> useCase(
  name: String,
  errors: (Failure<E>) -> R,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend context(Raise<E>) UseCaseScope.(input: I) -> O,
): UseCase<I, R, O> = UseCase { input, context ->
  withCorrelationId(context) {
    UseCaseRun(name, config, context).execute<E, O> { raise, scope -> body(raise, scope, input) }.mapLeft(errors)
  }
}

/**
 * What a use case can do besides ordinary Kotlin: run named steps, record events and add log fields.
 *
 * Share a step, or several, between use cases by writing an extension function. If it raises errors, declare them
 * the way your domain functions do:
 *
 * ```kotlin
 * context(_: Raise<OrderError>)
 * suspend fun UseCaseScope.chargeCard(payments: Payments, token: String, total: Long): String =
 *   step("charge-card", undo = { payments.refund(it) }) { payments.charge(token, total) }
 * ```
 *
 * All functions are safe to call from coroutines you start yourself, as long as they finish before the block does.
 */
public open class UseCaseScope internal constructor(private val run: UseCaseRun, private val inside: StepRun? = null) {
  /** The request metadata the caller passed. */
  public val context: UseCaseContext get() = run.context

  /**
   * Runs [block] and returns its value. Its name, duration and outcome are recorded, and a failure inside it is
   * reported as this step's. If the block gets an `Either`, call `bind()` on it there. A block that returns an `Either`
   * crashes the use case, so that an error can't go unnoticed.
   *
   * @param name A stable name for logs and summaries. Do not include user or request data.
   */
  public suspend fun <A> step(name: String, block: suspend StepScope.() -> A): A = record(name, block)

  /**
   * Runs [block] as a step that can be undone. If the use case later fails, crashes or is cancelled, [undo] runs with
   * the value the step returned.
   *
   * Undos run in reverse order. One that fails is logged and does not stop the others. It can raise an error of any
   * type, or return it in an `Either`. Undos run in this process only, so they do not survive a crash of the process,
   * and a step that failed itself is not undone. Limit how long they take with
   * [undoTimeout][UseCaseConfigBuilder.undoTimeout].
   *
   * @param name A stable name for logs and summaries. Do not include user or request data.
   */
  @IgnorableReturnValue
  public suspend fun <A> step(
    name: String,
    undo: suspend context(Raise<Any?>) StepScope.(value: A) -> Any?,
    block: suspend StepScope.() -> A,
  ): A {
    val value = record(name, block)
    run.undoLater(name) { raise, step -> undo(raise, StepScope(run, step), value) }
    return value
  }

  private suspend fun <A> record(name: String, block: suspend StepScope.() -> A): A =
    run.record(name, parent = inside) { step ->
      StepScope(run, step).block().also { if (it is Either<*, *>) throw StepReturnedEitherException(name) }
    }

  /**
   * Runs [block]. If it fails, undoes the steps it finished and drops the events it emitted before the failure goes on,
   * so a fallback or another attempt starts clean. If it succeeds, its steps are undone when the use case fails later,
   * like any others.
   *
   * ```kotlin
   * recover({
   *   undoOnFailure {
   *     step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(order) }
   *     step("charge-card") { payments.charge(token, total) }
   *   }
   * }) { _: OrderError -> step("back-order") { suppliers.order(order) } }
   * ```
   *
   * What [launch] starts doesn't belong to the block, and events that an undo emits stay. The block has a coroutine
   * context of its own, so it can't emit to a flow around it.
   */
  @IgnorableReturnValue
  public suspend fun <A> undoOnFailure(block: suspend () -> A): A = run.undoOnFailure(block)

  /**
   * Runs [a] and [b] at the same time. Each can hold any number of steps. If both raise an error, the use case fails
   * with the first one in the order written here.
   */
  public suspend fun <A, B> parallel(
    a: suspend () -> A,
    b: suspend () -> B,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Pair<A, B> {
    val results = run.inParallel(listOf(a, b), policy)
    @Suppress("UNCHECKED_CAST")
    return Pair(results[0] as A, results[1] as B)
  }

  /** Runs [a], [b] and [c] at the same time. */
  public suspend fun <A, B, C> parallel(
    a: suspend () -> A,
    b: suspend () -> B,
    c: suspend () -> C,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
  ): Triple<A, B, C> {
    val results = run.inParallel(listOf(a, b, c), policy)
    @Suppress("UNCHECKED_CAST")
    return Triple(results[0] as A, results[1] as B, results[2] as C)
  }

  /**
   * Runs [block] for every item at the same time and returns the results in the order of [items].
   *
   * ```kotlin
   * parallel(order.lines) { line -> step("reserve-stock") { stock.reserve(line) } }
   * ```
   *
   * @param concurrency How many items run at the same time at most. There is no limit by default, so set one when each
   * item needs something scarce, such as a database connection.
   */
  @IgnorableReturnValue
  public suspend fun <T, A> parallel(
    items: Iterable<T>,
    concurrency: Int = Int.MAX_VALUE,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    block: suspend (item: T) -> A,
  ): List<A> {
    require(concurrency > 0) { "concurrency must be positive, was $concurrency" }
    return run.inParallel(items.map { item -> suspend { block(item) } }, policy, concurrency)
  }

  /**
   * Starts a step the outcome does not depend on, such as an email. If it fails, the use case still succeeds, and the
   * summary lists the step in [launchedFailures][UseCaseSummary.launchedFailures]. The block can raise an error of any
   * type, or return it in an `Either`, because the error ends only this step.
   *
   * The use case returns only once launched work has finished, so give anything that talks to the network a [timeout]
   * here or a [launchTimeout][UseCaseConfigBuilder.launchTimeout] in the config.
   */
  public fun <A> launch(
    name: String,
    timeout: Duration? = null,
    block: suspend context(Raise<Any?>) StepScope.() -> A,
  ) {
    require(timeout == null || timeout.isPositive()) { "timeout must be positive, was $timeout" }
    run.launch(name, timeout ?: run.config.launchTimeout) { raise, step -> block(raise, StepScope(run, step)) }
  }

  /**
   * Records a domain event. [onEvents][UseCaseConfigBuilder.onEvents] receives every event once the use case
   * succeeds. An event stays recorded even if its step fails and is retried, so emit it after the work it describes. Only
   * an [undoOnFailure] block that fails takes its events with it.
   */
  public suspend fun emit(event: Event) {
    run.emit(event)
  }

  /**
   * Adds a field to the finish log and the summary. This is the only way your data gets into them, so choose values
   * that are safe there.
   */
  public fun logField(name: String, value: Any?) {
    run.fields.add(name to value)
  }
}

/**
 * What the block of a step can do: the same as the use case around it. Only a step has this type, so a function that
 * asks for it can't be called anywhere else:
 *
 * ```kotlin
 * context(_: StepScope)
 * suspend fun save(order: Order) { ... }
 * ```
 *
 * [Launched][UseCaseScope.launch] blocks and undos are steps too.
 */
public class StepScope internal constructor(run: UseCaseRun, step: StepRun) : UseCaseScope(run, inside = step)

/** Its name says what's wrong also in a log without messages. */
private class StepReturnedEitherException(step: String) :
  IllegalStateException("Step $step returned an Either. Call bind() on it inside the step, or handle its error there.")

/** Controls what happens to parallel work when part of it fails. */
public enum class ParallelErrorPolicy {
  /** Wait for everything, then fail with the first error in the order written. */
  WaitAll,

  /** Cancel the rest on the first failure. */
  FailFast,
}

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
 * The block is an Arrow [Raise], so `ensure`, `raise` and `bind` stop the use case with an error of type [E]. A
 * thrown exception stops it with [Failure.Unexpected].
 *
 * @param name A stable name for logs and summaries. Do not include user or request data.
 * @param config Usually one [UseCaseConfig] shared by the application.
 */
public fun <I, E, O> useCase(
  name: String,
  config: UseCaseConfig = UseCaseConfig.Default,
  body: suspend UseCaseBody<E>.(input: I) -> O,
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
  body: suspend UseCaseBody<E>.(input: I) -> O,
): UseCase<I, R, O> = UseCase { input, context ->
  withCorrelationId(context) { UseCaseRun(name, config, context).execute<E, O> { body(input) }.mapLeft(errors) }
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
public sealed class UseCaseScope(private val run: UseCaseRun) {
  /** The request metadata the caller passed. */
  public val context: UseCaseContext get() = run.context

  /**
   * Runs [block] and returns its value. Its name, duration and outcome are recorded, and a failure inside it is
   * reported as this step's. If the block gets an `Either`, call `bind()` on it there, or its error goes unnoticed.
   *
   * @param name A stable name for logs and summaries. Do not include user or request data.
   */
  public suspend fun <A> step(name: String, block: suspend () -> A): A = run.record(name, block)

  /**
   * Runs [block] as a step that can be undone. If the use case later fails, crashes or is cancelled, [undo] runs with
   * the value the step returned.
   *
   * Undos run in reverse order. One that throws is logged and does not stop the others. They run in this process only,
   * so they do not survive a crash of the process, and a step that failed itself is not undone.
   *
   * @param name A stable name for logs and summaries. Do not include user or request data.
   */
  @IgnorableReturnValue
  public suspend fun <A> step(name: String, undo: suspend (value: A) -> Unit, block: suspend () -> A): A {
    val value = run.record(name, block)
    run.undoLater(name) { undo(value) }
    return value
  }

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
   */
  @IgnorableReturnValue
  public suspend fun <T, A> parallel(
    items: Iterable<T>,
    policy: ParallelErrorPolicy = ParallelErrorPolicy.WaitAll,
    block: suspend (item: T) -> A,
  ): List<A> = run.inParallel(items.map { item -> suspend { block(item) } }, policy)

  /**
   * Starts a step the outcome does not depend on, such as an email. If it fails, the use case still succeeds, and the
   * summary lists the step in [launchedFailures][UseCaseSummary.launchedFailures].
   *
   * The use case returns only once launched work has finished, so give anything that talks to the network a [timeout]
   * here or a [launchTimeout][UseCaseConfigBuilder.launchTimeout] in the config.
   */
  public fun launch(name: String, timeout: Duration? = null, block: suspend () -> Unit) {
    require(timeout == null || timeout.isPositive()) { "timeout must be positive, was $timeout" }
    run.launch(name, timeout ?: run.config.launchTimeout, block)
  }

  /**
   * Records a domain event. [onEvents][UseCaseConfigBuilder.onEvents] receives every event once the use case
   * succeeds. An event stays recorded even if its step fails and is retried, so emit it after the work it describes.
   */
  public fun emit(event: Event) {
    run.events.add(event)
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
 * The receiver of a [useCase] block: a [UseCaseScope] that is also an Arrow [Raise] for the use case's error type.
 *
 * Don't write extension functions on this class. Their errors would skip any `recover`, `retry` or `either` around the
 * call and always end the use case. [UseCaseScope] shows what to write instead.
 */
public class UseCaseBody<in E> internal constructor(raise: Raise<E>, run: UseCaseRun) : UseCaseScope(run), Raise<E> by raise

/** Controls what happens to parallel work when part of it fails. */
public enum class ParallelErrorPolicy {
  /** Wait for everything, then fail with the first error in the order written. */
  WaitAll,

  /** Cancel the rest on the first failure. */
  FailFast,
}

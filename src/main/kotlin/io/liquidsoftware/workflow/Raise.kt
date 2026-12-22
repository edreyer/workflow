@file:MustUseReturnValues

package io.liquidsoftware.workflow

import arrow.core.raise.DelicateRaiseApi
import arrow.core.raise.Raise
import arrow.core.raise.RaiseCancellationException
import arrow.resilience.Schedule
import arrow.core.raise.recover as arrowRecover
import arrow.resilience.retry as arrowRetry

// Arrow has these two only for a Raise that is the receiver. Its `arrow.core.raise.context` package has the rest.

/**
 * Runs [block]. If it raises an error, returns what [recover] makes of the error. This is Arrow's `recover` for code
 * whose [Raise] is in its context, such as a [useCase] block.
 *
 * ```kotlin
 * val discount = recover({ step("apply-coupon") { catalog.discount(coupon) } }) { _: OrderError -> 0L }
 * ```
 */
@IgnorableReturnValue
public inline fun <E, A> recover(block: context(Raise<E>) () -> A, recover: (error: E) -> A): A =
  arrowRecover({ block(visibleToSteps()) }, recover)

/**
 * Runs [action] again when it raises an error, for as long as [schedule] says so. Then it raises the last error. This
 * is Arrow's `retry` for code whose [Raise] is in its context, such as a [useCase] block.
 *
 * ```kotlin
 * retry(Schedule.recurs(2)) { step("charge-card") { payments.charge(token, total) } }
 * ```
 */
@IgnorableReturnValue
context(raise: Raise<E>)
public suspend inline fun <E, A> retry(schedule: Schedule<E, *>, action: context(Raise<E>) () -> A): A =
  raise.arrowRetry(schedule) { action(visibleToSteps()) }

/** Raises to this [Raise]. Arrow shows an error only to its handler, so this also attaches it for the steps in between. */
@PublishedApi
@OptIn(DelicateRaiseApi::class)
internal fun <E> Raise<E>.visibleToSteps(): Raise<E> = object : Raise<E> {
  override fun raise(r: E): Nothing = try {
    this@visibleToSteps.raise(r)
  } catch (ex: RaiseCancellationException) {
    ex.addSuppressed(RaisedError(r))
    throw ex
  }
}

/** Carries a raised error on Arrow's exception. It has no message, because the error can hold user data. */
private class RaisedError(val error: Any?) : Exception(null, null, false, false)

/** The error behind Arrow's exception. `null` if it went to a handler of Arrow's own, such as `withError`. */
internal fun Throwable.raisedError(): Failure.Raised<Any?>? =
  suppressedExceptions.firstNotNullOfOrNull { it as? RaisedError }?.let { Failure.Raised(it.error) }

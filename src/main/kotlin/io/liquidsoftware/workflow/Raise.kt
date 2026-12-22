@file:MustUseReturnValues

package io.liquidsoftware.workflow

import arrow.core.raise.Raise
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
  arrowRecover({ block(this) }, recover)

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
  raise.arrowRetry(schedule) { action(this) }

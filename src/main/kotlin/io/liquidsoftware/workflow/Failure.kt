@file:MustUseReturnValues

package io.liquidsoftware.workflow

/**
 * Why a use case failed: your application raised an error, or something threw an exception. The `errors` mapper of
 * [useCase] receives one, so its `when` can be exhaustive:
 *
 * ```kotlin
 * fun toApiError(failure: Failure<OrderError>): ApiError = when (failure) {
 *   is Failure.Raised -> when (val error = failure.error) {
 *     OrderError.EmptyOrder -> ApiError.BadRequest("Order has no items")
 *     is OrderError.PaymentDeclined -> ApiError.PaymentRequired(error.reason)
 *   }
 *   is Failure.Unexpected -> ApiError.Internal
 * }
 * ```
 */
public sealed interface Failure<out E> {
  /** The use case raised [error]. */
  public data class Raised<out E>(val error: E) : Failure<E>

  /** The use case threw [cause]. The library has already logged it. */
  public data class Unexpected(val cause: Throwable) : Failure<Nothing>
}

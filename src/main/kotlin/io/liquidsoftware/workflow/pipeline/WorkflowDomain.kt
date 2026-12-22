@file:MustUseReturnValues

package io.liquidsoftware.workflow.pipeline

import io.liquidsoftware.workflow.Event
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCaseContext
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration

internal const val PIPELINE_DEPRECATED: String =
  "The pipeline DSL is replaced by io.liquidsoftware.workflow.useCase and will be removed in the next release. " +
    "docs/migrations/0.14.0.md shows how to convert a use case."

/**
 * Returns the last event of type [T], or `null` when none was emitted.
 */
public inline fun <reified T : Event> List<Event>.lastEvent(): T? =
  lastOrNull { it is T } as T?

/**
 * The outcome of running a workflow step on its own: the new state, the events the step emitted,
 * and the context it ran with.
 */
public data class WorkflowResult<out S>(
  val state: S,
  val events: List<Event> = emptyList(),
  val context: UseCaseContext = UseCaseContext(),
)

/**
 * One workflow step run, recorded for logging and [UseCaseSummary].
 *
 * @property duration Measured with a monotonic clock; [startTime] and [endTime] are wall-clock
 * timestamps for display only.
 */
public data class WorkflowExecution(
  @Deprecated("Always equal to workflowId.", ReplaceWith("workflowId"))
  val workflowName: String,
  val workflowId: String,
  val startTime: Instant,
  val endTime: Instant,
  val duration: Duration,
  val succeeded: Boolean,
)

/**
 * The use case was assembled in a way that cannot run, such as a `requireEvent` for an event no step
 * emits, or a `startWith` that returns an `Either`. It is a programmer error, so it reaches the
 * `errors` mapper as the cause of a [Failure.Unexpected], and summaries report its class name.
 */
public class WorkflowCompositionException(message: String) : IllegalStateException(message)

/**
 * Former marker for workflow state. Any type can now be workflow state.
 */
@Deprecated("Any type can be workflow state. Remove this supertype.")
public interface WorkflowState

/**
 * Former marker for use case input. Any type can now be use case input.
 */
@Deprecated("Any type can be use case input. Remove this supertype.")
public interface UseCaseCommand

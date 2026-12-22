package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.context.bind
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class) // currentTime
class LaunchTest {
  private data object Invalid

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }
  private fun outcomes() = summaries.last().steps.associate { it.name to it.outcome }

  @Test
  fun `launched work never changes the outcome, and its failures are in the summary`() = runTest {
    val run = useCase<_, Nothing, _>("Notify", config = config) { _: Unit ->
      launch("raises") { delay(5); ensure(false) { Invalid } }
      launch("throws") { delay(6); error("bug") }
      launch("cancels-itself") { delay(7); currentCoroutineContext().cancel(); delay(1) }
      launch("hangs", timeout = 1.seconds) { awaitCancellation() }
      launch("works") { delay(20) }
      "done"
    }

    assertEquals(Either.Right("done"), run(Unit))
    assertEquals(Outcome.Succeeded, summaries.last().outcome)
    assertEquals(null, summaries.last().stoppedAt)
    assertEquals(listOf("raises", "throws", "cancels-itself", "hangs"), summaries.last().launchedFailures)
    assertEquals(
      mapOf(
        "raises" to Outcome.Failed,
        "throws" to Outcome.Crashed,
        "cancels-itself" to Outcome.Crashed,
        "works" to Outcome.Succeeded,
        "hangs" to Outcome.Cancelled,
      ),
      outcomes(),
    )
  }

  @Test
  fun `an error of launched work is in the summary, whichever type it has and wherever the work started`() = runTest {
    val run = useCase<_, Nothing, _>("Notify", config = config) { _: Unit ->
      launch("raises") { raise(Invalid) }
      launch("binds") { Either.Left("no address").bind() }
      launch("forgets-bind") { Either.Left(Invalid) }
      recover({ launch("outlives-recover") { delay(5); raise(Invalid) }; "done" }) { _: Invalid -> "never" }
    }

    assertEquals(Either.Right("done"), run(Unit))
    assertEquals(setOf("raises", "binds", "forgets-bind", "outlives-recover"), summaries.single().launchedFailures.toSet())
    assertEquals(
      mapOf(
        "raises" to Failure.Raised(Invalid),
        "binds" to Failure.Raised("no address"),
        "forgets-bind" to Failure.Raised(Invalid),
        "outlives-recover" to Failure.Raised(Invalid),
      ),
      summaries.single().steps.associate { it.name to it.failure },
    )
    assertEquals(setOf(Outcome.Failed), outcomes().values.toSet())
  }

  @Test
  fun `the use case waits for launched work, also after it fails`() = runTest {
    val run = useCase("Notify", config = config) { ok: Boolean ->
      launch("email") { delay(20) }
      ensure(ok) { Invalid }
    }

    assertEquals(Either.Right(Unit), run(true))
    assertEquals(20, currentTime)
    assertEquals(Either.Left(Failure.Raised(Invalid)), run(false))
    assertEquals(40, currentTime)
    assertEquals(Outcome.Succeeded, outcomes()["email"])
  }

  @Test
  fun `the config's time limit applies unless the step has its own`() = runTest {
    val run = useCase<_, Nothing, _>("Notify", config = useCaseConfig(config) { launchTimeout(1.seconds) }) { _: Unit ->
      launch("default") { delay(2.seconds) }
      launch("own", timeout = 3.seconds) { delay(2.seconds) }
    }

    assertEquals(Either.Right(Unit), run(Unit))
    assertEquals(listOf("default"), summaries.last().launchedFailures)
  }

  @Test
  fun `a time limit must be positive`() = runTest {
    val _ = assertFailsWith<IllegalArgumentException> { useCaseConfig { launchTimeout(Duration.ZERO) } }
    val run = useCase<_, Nothing, _>("Notify") { _: Unit -> launch("email", timeout = Duration.ZERO) { } }

    assertIs<IllegalArgumentException>(assertIs<Failure.Unexpected>(run(Unit).leftOrNull()).cause)
  }

  @Test
  fun `steps, events and parallel work are allowed in launched work`() = runTest {
    val events = mutableListOf<Event>()
    val sent = object : Event {}
    val run = useCase<_, Nothing, _>("Notify", config = useCaseConfig(config) { onEvents { events += it } }) { _: Unit ->
      launch("notify") { parallel(listOf("email", "sms")) { step(it) { delay(5) } }; emit(sent) }
    }

    assertEquals(Either.Right(Unit), run(Unit))
    assertEquals(setOf("notify", "email", "sms"), outcomes().keys)
    assertEquals(listOf<Event>(sent), events)
  }

  @Test
  fun `a caller that gives up cancels launched work`() = runTest {
    val run = useCase<_, Nothing, _>("Notify", config = config) { _: Unit -> launch("email") { awaitCancellation() } }

    val _ = assertFailsWith<CancellationException> { kotlinx.coroutines.withTimeout(1.seconds) { run(Unit) } }
    assertEquals(Outcome.Cancelled, summaries.single().outcome)
    assertEquals(mapOf("email" to Outcome.Cancelled), outcomes())
    assertEquals(emptyList(), summaries.single().launchedFailures)
  }
}

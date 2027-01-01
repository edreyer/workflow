package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.context.bind
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import arrow.core.raise.context.withError
import arrow.resilience.Schedule
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class UseCaseSummaryTest {
  private data class Declined(val cardToken: String)

  private val summaries = mutableListOf<UseCaseSummary>()
  private val config = useCaseConfig { onSummary { summaries += it } }

  @Test
  fun `describes a success`() = runBlocking {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      logField("items", 3)
      step("charge-card") { Thread.sleep(20) }
      emit(object : Event {})
    }
    val _ = run(Unit, UseCaseContext.of(UseCaseContext.CORRELATION_ID to "req-1"))

    val summary = summaries.single()
    assertEquals("PlaceOrder", summary.useCaseName)
    assertEquals(Outcome.Succeeded, summary.outcome)
    assertEquals(null, summary.failure)
    assertEquals(null, summary.errorType)
    assertEquals(null, summary.stoppedAt)
    assertEquals(1, summary.eventsCount)
    assertEquals("req-1", summary.correlationId)
    assertEquals(mapOf<String, Any?>("items" to 3), summary.logFields)
    assertEquals(true, summary.steps.single().duration in 20.milliseconds..summary.duration)
  }

  @Test
  fun `describes a raised error, an exception and a failure outside any step`() = runTest {
    val bug = IllegalStateException("bug")
    val run = useCase("PlaceOrder", config = config) { problem: String ->
      step("first") { }
      if (problem == "outside") raise(Declined("tok-1"))
      step("charge-card") { if (problem == "raise") raise(Declined("tok-1")) else throw bug }
    }
    for (problem in listOf("raise", "throw", "outside")) {
      val _ = run(problem)
    }

    assertEquals(listOf(Outcome.Failed, Outcome.Crashed, Outcome.Failed), summaries.map { it.outcome })
    assertEquals(listOf("charge-card", "charge-card", null), summaries.map { it.stoppedAt })
    assertEquals(listOf<String?>("Declined", "IllegalStateException", "Declined"), summaries.map { it.errorType })
    assertEquals(Failure.Raised(Declined("tok-1")), summaries[0].failure)
    assertSame(bug, assertIs<Failure.Unexpected>(summaries[1].failure).cause)
  }

  @Test
  fun `each step has its error or exception, also when the use case went on`() = runTest {
    val bug = IllegalStateException("bug")
    var calls = 0
    val run = useCase<_, Declined, _>("PlaceOrder", config = config) { _: Unit ->
      recover({ step("recovered") { step("inner") { raise(Declined("tok-1")) } } }) { _: Declined -> }
      retry(Schedule.recurs(1)) { step("retried") { ensure(++calls > 1) { Declined("tok-2") } } }
      try { step("caught") { check(false) { throw bug } } } catch (_: IllegalStateException) { }
      launch("launched") { step("send") { raise("bounced") } }
      parallel(listOf("tok-3", "tok-4")) { step(it) { raise(Declined(it)) } }
    }
    val _ = run(Unit)

    assertEquals(
      listOf(
        "inner" to Failure.Raised(Declined("tok-1")), "recovered" to Failure.Raised(Declined("tok-1")),
        "retried" to Failure.Raised(Declined("tok-2")), "retried" to null,
        "caught" to Failure.Unexpected(bug),
        "tok-3" to Failure.Raised(Declined("tok-3")), "tok-4" to Failure.Raised(Declined("tok-4")),
        "send" to Failure.Raised("bounced"), "launched" to Failure.Raised("bounced"),
      ).sortedBy { it.first },
      summaries.single().steps.map { it.name to it.failure }.sortedBy { it.first },
    )
  }

  @Test
  fun `a step doesn't know an error that went to Arrow's own handlers`() = runTest {
    val run = useCase<_, String, _>("PlaceOrder", config = config) { _: Unit ->
      withError({ _: Declined -> "declined" }) { step("charge-card") { raise(Declined("tok-1")) } }
    }

    assertEquals(Either.Left(Failure.Raised("declined")), run(Unit))
    assertEquals(listOf(Outcome.Failed to null), summaries.single().steps.map { it.outcome to it.failure })
  }

  @Test
  fun `a step knows the step it ran in`() = runTest {
    val inner = useCase<_, Nothing, _>("PriceOrder", config = config) { _: Unit -> step("price-items") { } }
    val run = useCase<_, Failure<Nothing>, _>("PlaceOrder", config = config) { _: Unit ->
      step("outer") {
        parallel(listOf("one", "two")) { step(it) { step("inside-$it") { withContext(Dispatchers.Default) { delay(1) } } } }
        launch("email") { step("render") { } }
        step("price-order") { inner(Unit).bind() }
      }
      step("last") { }
    }
    val _ = run(Unit)

    val (priceOrder, placeOrder) = summaries
    assertEquals(mapOf("price-items" to null), priceOrder.steps.associate { it.name to it.parent?.name })
    assertEquals(
      mapOf(
        "outer" to null, "one" to "outer", "two" to "outer", "inside-one" to "one", "inside-two" to "two",
        "price-order" to "outer", "last" to null, "email" to null, "render" to "email",
      ),
      placeOrder.steps.associate { it.name to it.parent?.name },
    )
  }

  @Test
  fun `steps of the same name are told apart by the step they ran in`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      parallel(listOf(1, 2, 3)) { item -> step("item") { step("load") { if (item == 2) error("bug") } } }
    }
    val _ = run(Unit)

    val (loads, items) = summaries.single().steps.partition { it.name == "load" }
    assertEquals(items.toSet(), loads.map { it.parent }.toSet())
    assertEquals(3, items.toSet().size)
    loads.forEach { load ->
      val item = load.parent!!
      assertEquals(load.outcome, item.outcome)
      assertTrue(item.duration >= load.duration && item.startedAt <= load.startedAt)
    }
  }

  @Test
  fun `a caller that gives up still gets a summary`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      step("load-customer") { }
      step("charge-card") { awaitCancellation() }
    }

    assertEquals(null, withTimeoutOrNull(2.seconds) { run(Unit) })
    assertEquals(Outcome.Cancelled, summaries.single().outcome)
    assertEquals("charge-card", summaries.single().stoppedAt)
    assertEquals(null, summaries.single().failure)
  }

  @Test
  fun `a caller that gives up is not blamed on a time limit handled earlier`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { parallel: Boolean ->
      withTimeoutOrNull(1.milliseconds) { step("ask-supplier") { awaitCancellation() } }
      if (parallel) parallel(listOf("check-stock", "charge-card")) { step(it) { if (it == "charge-card") awaitCancellation() } }
      else step("outer") { step("charge-card") { awaitCancellation() } }
    }

    for (parallel in listOf(true, false)) {
      assertEquals(null, withTimeoutOrNull(2.seconds) { run(parallel) })
      assertEquals("charge-card", summaries.last().stoppedAt)
    }
  }

  @Test
  fun `an error the JVM should not hide still gets a summary`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit -> step("charge-card") { throw NoClassDefFoundError("Gateway") } }

    val _ = assertFailsWith<NoClassDefFoundError> { run(Unit) }
    assertEquals(Outcome.Crashed, summaries.single().outcome)
    assertEquals("charge-card", summaries.single().stoppedAt)
  }

  @Test
  fun `the innermost failed step gets the blame`() = runTest {
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      step("outer") { step("inner") { raise(Declined("tok-1")) } }
    }
    val _ = run(Unit)

    assertEquals("inner", summaries.single().stoppedAt)
    assertEquals(listOf("inner", "outer"), summaries.single().steps.map { it.name })
  }

  @Test
  fun `a step that throws in the caller's own coroutine gets the blame`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { _: Unit ->
      coroutineScope { async { step("charge-card") { error("bug") } }.await() }
    }
    val _ = run(Unit)

    assertEquals("charge-card", summaries.single().stoppedAt)
  }

  @Test
  fun `toString and Arrow's exception leave out what can hold user data`() = runTest {
    var trace = ""
    val run = useCase("PlaceOrder", config = config) { _: Unit ->
      logField("email", "alice@example.com")
      launch("receipt") { error("alice@example.com") }
      step("charge-card") { try { raise(Declined("tok-1")) } catch (ex: CancellationException) { trace = ex.stackTraceToString(); throw ex } }
    }
    val _ = run(Unit)

    assertFalse("tok-1" in trace, trace)
    val text = summaries.single().toString()
    assertContains(text, "outcome=failed")
    assertContains(text, "stoppedAt=charge-card, errorType=Declined, launchedFailures=receipt")
    assertFalse("tok-1" in text || "alice" in text, text)
    assertEquals("StepRun(name=charge-card, outcome=Failed", summaries.single().steps.first().toString().substringBefore(", duration"))
    assertEquals("Declined)", summaries.single().steps.first().toString().substringAfter("errorType="))
  }

  @Test
  fun `every listener is called although one throws, and the result stays`() = runTest {
    val run = useCase("PlaceOrder", config = useCaseConfig(useCaseConfig { onSummary { error("bug") } }) { onSummary { summaries += it } }) { ok: Boolean ->
      ensure(ok) { Declined("tok-1") }
    }

    assertEquals(Either.Right(Unit), run(true))
    assertEquals(Either.Left(Failure.Raised(Declined("tok-1"))), run(false))
    assertEquals(2, summaries.size)
  }
}

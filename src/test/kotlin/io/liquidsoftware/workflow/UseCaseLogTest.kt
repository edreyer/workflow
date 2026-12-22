package io.liquidsoftware.workflow

import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import arrow.resilience.Schedule
import arrow.resilience.retry
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

class UseCaseLogTest {
  private data class Declined(val cardToken: String)

  private val logger = LoggerFactory.getLogger("io.liquidsoftware.workflow.UseCase") as Logger
  private val logged = ListAppender<ILoggingEvent>()

  @BeforeTest
  fun listen() {
    logger.level = Level.INFO // crashes must not depend on debug logging
    logged.start()
    logger.addAppender(logged)
  }

  @AfterTest
  fun stop() {
    logger.detachAppender(logged)
    logger.level = null
  }

  private fun lines() = logged.list.map { "${it.level} ${it.formattedMessage}" }

  private fun output(): String {
    val layout = PatternLayout().apply { context = logger.loggerContext; pattern = "%level %msg%n%ex"; start() }
    return logged.list.joinToString("") { layout.doLayout(it) }
  }

  private fun rejectCard(cardToken: String): Nothing =
    throw IllegalStateException("gateway rejected $cardToken", IllegalArgumentException("bad token $cardToken"))

  @Test
  fun `a run logs its start and finish at debug level`() = runTest {
    logger.level = Level.DEBUG
    val run = useCase("PlaceOrder") { ok: Boolean ->
      logField("items", 3)
      logField("outcome", "a built-in field wins")
      launch("receipt") { ensure(false) { Declined("tok-1") } }
      step("charge-card") { ensure(ok) { Declined("tok-1") } }
    }
    val _ = run(true)
    val _ = run(false)

    assertEquals(
      listOf(
        "DEBUG UseCase started name=PlaceOrder",
        "DEBUG UseCase finished name=PlaceOrder outcome=succeeded durationMs=_ steps=2 events=0 launchedFailures=receipt items=3",
        "DEBUG UseCase started name=PlaceOrder",
        "DEBUG UseCase finished name=PlaceOrder outcome=failed durationMs=_ steps=2 events=0 stoppedAt=charge-card errorType=Declined launchedFailures=receipt items=3",
      ),
      lines().map { it.replace(Regex("durationMs=\\d+"), "durationMs=_") },
    )
  }

  @Test
  fun `a crash is logged with its step, stack trace and causes, but no messages`() = runTest {
    val run = useCase<_, Nothing, _>("PlaceOrder") { token: String -> step("charge-card") { rejectCard(token) } }
    val _ = run("tok-secret")

    assertEquals(listOf("ERROR UseCase crashed name=PlaceOrder step=charge-card"), lines())
    assertContains(output(), "java.lang.IllegalStateException (message redacted)")
    assertContains(output(), "UseCaseLogTest.rejectCard(UseCaseLogTest.kt:")
    assertContains(output(), "Caused by: java.lang.IllegalArgumentException (message redacted)")
    assertFalse("tok-secret" in output())
  }

  @Test
  fun `messages are logged when the application asks for them`() = runTest {
    val config = useCaseConfig { logExceptionMessages(true) }
    val run = useCase<_, Nothing, _>("PlaceOrder", config = config) { token: String -> rejectCard(token) }
    val _ = run("tok-secret")

    assertContains(output(), "ERROR UseCase crashed name=PlaceOrder step=none")
    assertContains(output(), "java.lang.IllegalStateException: gateway rejected tok-secret")
    assertContains(output(), "Caused by: java.lang.IllegalArgumentException: bad token tok-secret")
  }

  @Test
  fun `raised errors and expired time limits of launched work are not crashes`() = runTest {
    val run = useCase("PlaceOrder") { token: String ->
      launch("receipt") { raise(Declined(token)) }
      recover({ launch("points") { delay(5); raise(Declined(token)) } }) { _: Declined -> }
      launch("warehouse", timeout = 1.seconds) { awaitCancellation() }
      step("charge-card") { raise(Declined(token)) }
    }
    val _ = run("tok-secret")

    assertEquals(emptyList(), lines())
  }

  @Test
  fun `an exception that the application catches or retries is not logged`() = runTest {
    val steps = mutableListOf<StepRun>()
    val run = useCase<_, Nothing, _>("PlaceOrder", config = useCaseConfig { onSummary { steps += it.steps } }) { token: String ->
      var attempts = 0
      Schedule.recurs<IllegalStateException>(1).retry { step("charge-card") { if (++attempts == 1) rejectCard(token) } }
      try {
        step("load-points") { rejectCard(token) }
      } catch (_: IllegalStateException) {
        0
      }
    }
    val _ = run("tok-secret")

    assertEquals(emptyList(), lines())
    assertEquals(listOf(Outcome.Crashed, Outcome.Succeeded, Outcome.Crashed), steps.map { it.outcome })
  }

  @Test
  fun `a crash that the result does not show is logged`() = runTest {
    val config = useCaseConfig { onSummary { error("summary") }; onEvents { error("events") } }
    val run = useCase("PlaceOrder", config = config) { problem: String ->
      emit(object : Event {})
      if (problem == "launch") launch("receipt") { error("bug") }
      if (problem == "undo") {
        step("charge-card", undo = { error("bug") }) { }
        step("reserve-stock", undo = { raise(Declined("tok-secret")) }) { }
        raise(Declined("tok-secret"))
      }
      if (problem == "parallel crash") {
        val _ = parallel({ step("reserve-stock") { error("bug") } }, { step("charge-card") { raise(Declined("tok-secret")) } })
      }
      if (problem == "parallel") {
        val _ = parallel(
          { step("charge-card") { delay(10); raise(Declined("tok-secret")) } },
          { step("reserve-stock") { error("bug") } },
          { error("bug") },
        )
      }
    }
    fun crash(step: String) = "ERROR UseCase crashed name=PlaceOrder step=$step"

    val _ = run("launch")
    assertEquals(listOf(crash("receipt"), crash("onSummary"), crash("onEvents")), lines())
    logged.list.clear()
    val _ = run("undo")
    assertEquals(
      listOf("ERROR UseCase undo raised an error name=PlaceOrder step=reserve-stock errorType=Declined", crash("undo charge-card"), crash("onSummary")),
      lines(),
    )
    logged.list.clear()
    val _ = run("parallel")
    assertEquals(listOf(crash("reserve-stock"), crash("none"), crash("onSummary")), lines())
    logged.list.clear()
    val _ = run("parallel crash")
    assertEquals(listOf(crash("reserve-stock"), crash("onSummary")), lines())
  }

  @Test
  fun `an undo that runs out of time is logged`() = runTest {
    val run = useCase("PlaceOrder", config = useCaseConfig { undoTimeout(1.seconds) }) { _: Unit ->
      step("charge-card", undo = { awaitCancellation() }) { }
      raise(Declined("tok-secret"))
    }
    val _ = run(Unit)

    assertEquals(listOf("ERROR UseCase undo timed out name=PlaceOrder step=charge-card"), lines())
  }

  @Test
  fun `an exception thrown while cancelled work cleans up is logged once`() = runTest {
    val summaries = mutableListOf<UseCaseSummary>()
    suspend fun crashInCleanup(): Nothing = try { awaitCancellation() } finally { error("bug") }
    val run = useCase("PlaceOrder", config = useCaseConfig { onSummary { summaries += it } }) { where: String ->
      when (where) {
        "sibling" -> {
          val _ = parallel(
            { step("reserve-stock") { crashInCleanup() } },
            { step("charge-card") { delay(1); raise(Declined("tok-secret")) } },
            policy = ParallelErrorPolicy.FailFast,
          )
        }
        "parallel" -> {
          val _ = parallel({ step("reserve-stock") { crashInCleanup() } }, { awaitCancellation() })
        }
        "body" -> step("reserve-stock") { crashInCleanup() }
        "undoOnFailure" -> undoOnFailure { step("reserve-stock") { crashInCleanup() } }
        "launch" -> launch("reserve-stock") { crashInCleanup() }
      }
    }
    val crash = listOf("ERROR UseCase crashed name=PlaceOrder step=reserve-stock")

    assertEquals(Failure.Raised(Declined("tok-secret")), run("sibling").leftOrNull())
    assertEquals(crash, lines())
    for (where in listOf("parallel", "body", "undoOnFailure", "launch")) {
      logged.list.clear()
      assertNull(withTimeoutOrNull(1.seconds) { run(where) }, where)
      assertEquals(crash, lines(), where)
      assertEquals(Outcome.Cancelled, summaries.last().outcome, where)
      assertEquals("reserve-stock", summaries.last().stoppedAt, where)
    }
  }

  @Test
  fun `an errors mapper that throws does not hide the crash`() = runTest {
    val run = useCase("PlaceOrder", errors = { _: Failure<Declined> -> error("mapper bug") }) { token: String ->
      step("charge-card") { rejectCard(token) }
    }
    val _ = runCatching { run("tok-secret") }

    assertEquals(listOf("ERROR UseCase crashed name=PlaceOrder step=charge-card"), lines())
  }
}

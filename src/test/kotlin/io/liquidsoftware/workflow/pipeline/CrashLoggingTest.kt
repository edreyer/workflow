@file:Suppress("DEPRECATION")

package io.liquidsoftware.workflow.pipeline

import arrow.core.Either
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory

/** An exception nobody expected always reaches the log, with its stack trace and without its message. */
class CrashLoggingTest {
  private data class CardDeclined(val cardToken: String)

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

  private fun output(): String {
    val layout = PatternLayout().apply { context = logger.loggerContext; pattern = "%level %msg%n%ex"; start() }
    return logged.list.joinToString("") { layout.doLayout(it) }
  }

  private fun rejectCard(cardToken: String): Nothing =
    throw IllegalStateException("gateway rejected $cardToken", IllegalArgumentException("bad token $cardToken"))

  private fun charging(config: UseCaseConfig = UseCaseConfig.Default, charge: suspend WorkflowStepScope<CardDeclined>.(String) -> Unit) =
    useCase<String, CardDeclined, Unit>("PlaceOrder", config = config) {
      startWith { it }.then("charge-card") { charge(it) }.result { }
    }

  @Test
  fun `a crash is logged with its step, stack trace and causes, but no messages`() = runTest {
    val _ = charging { rejectCard(it) }("tok-secret")

    assertEquals(Level.ERROR, logged.list.single().level)
    assertContains(output(), "ERROR UseCase crashed name=PlaceOrder step=charge-card")
    assertContains(output(), "java.lang.IllegalStateException (message redacted)")
    assertContains(output(), "CrashLoggingTest.rejectCard(CrashLoggingTest.kt:")
    assertContains(output(), "Caused by: java.lang.IllegalArgumentException (message redacted)")
    assertFalse("tok-secret" in output())
  }

  @Test
  fun `messages are logged when the application asks for them`() = runTest {
    val config = useCaseConfig { logExceptionMessages(true) }
    val _ = charging(config) { rejectCard(it) }("tok-secret")

    assertContains(output(), "java.lang.IllegalStateException: gateway rejected tok-secret")
    assertContains(output(), "Caused by: java.lang.IllegalArgumentException: bad token tok-secret")
  }

  @Test
  fun `a raised error is not a crash`() = runTest {
    assertEquals(Either.Left(Failure.Raised(CardDeclined("tok-secret"))), charging { raise(CardDeclined(it)) }("tok-secret"))

    assertEquals("", output())
  }

  @Test
  fun `a crash outside a step names none`() = runTest {
    val run = useCase<String, Nothing, Unit>("PlaceOrder") { startWith<Unit> { rejectCard(it) }.result { } }
    val _ = run("tok-secret")

    assertContains(output(), "ERROR UseCase crashed name=PlaceOrder step=none")
  }

  @Test
  fun `a crash in launched work is logged although the use case succeeds`() = runTest {
    val email = workflow<String, Unit, Nothing>("email-receipt") { rejectCard(it) }
    val slow = workflow<String, Unit, Nothing>("notify-warehouse") { awaitCancellation() }
    val run = useCase<String, Nothing, Unit>("PlaceOrder") {
      startWith { it }.thenLaunch(email).thenLaunch(slow, timeout = 1.seconds).result { }
    }

    assertEquals(Either.Right(Unit), run("tok-secret"))
    // The expired timeout is reported in the summary. It is not a bug, so it isn't logged as a crash.
    assertEquals(listOf("UseCase crashed name=PlaceOrder step=email-receipt"), logged.list.map { it.formattedMessage })
  }

  @Test
  fun `a crash in a parallel branch is logged although another branch's failure is returned`() = runTest {
    val declined = workflow<String, Unit, CardDeclined>("charge-card") { raise(CardDeclined(it)) }
    val crashed = workflow<String, Unit, Nothing>("reserve-stock") { rejectCard(it) }
    val alsoCrashed = workflow<String, Unit, Nothing>("load-customer") { rejectCard(it) }
    val branches = listOf(
      listOf(declined, crashed) to listOf("reserve-stock"),
      listOf(crashed, declined) to listOf("reserve-stock"),
      listOf(crashed, alsoCrashed) to listOf("load-customer", "reserve-stock"),
    )

    for ((steps, expected) in branches) {
      logged.list.clear()
      val joined = useCase<String, CardDeclined, Unit>("PlaceOrder") {
        startWith { it }.parallelJoin(steps[0], steps[1]) { _, _ -> }.result { }
      }
      val _ = joined("tok-secret")
      assertEquals(expected.map { "UseCase crashed name=PlaceOrder step=$it" }, logged.list.map { it.formattedMessage }.sorted())
    }
    logged.list.clear()
    val sideEffects = useCase<String, CardDeclined, Unit>("PlaceOrder") {
      startWith { it }.parallel(declined, crashed).result { }
    }
    val _ = sideEffects("tok-secret")
    assertEquals(listOf("UseCase crashed name=PlaceOrder step=reserve-stock"), logged.list.map { it.formattedMessage })
  }

  @Test
  fun `an errors mapper that throws does not hide the crash`() = runTest {
    val run = useCase<String, CardDeclined, Nothing, Unit>("PlaceOrder", errors = { error("mapper bug") }) {
      startWith { it }.then("charge-card") { rejectCard(it) }.result { }
    }
    val _ = runCatching { run("tok-secret") }

    assertContains(output(), "ERROR UseCase crashed name=PlaceOrder step=charge-card")
  }

  @Test
  fun `suppressed exceptions and circular causes are redacted too`() = runTest {
    val _ = charging { token ->
      val inner = IllegalArgumentException("inner $token")
      val outer = IllegalStateException("outer $token", inner)
      val _ = inner.initCause(outer)
      outer.addSuppressed(UnsupportedOperationException("suppressed $token"))
      throw outer
    }("tok-secret")

    assertContains(output(), "java.lang.IllegalStateException (message redacted)")
    assertContains(output(), "java.lang.UnsupportedOperationException (message redacted)")
    assertFalse("tok-secret" in output())
  }
}

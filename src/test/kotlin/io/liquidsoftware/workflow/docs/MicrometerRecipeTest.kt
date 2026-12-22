package io.liquidsoftware.workflow.docs.micrometer

import arrow.core.raise.context.ensure
import io.liquidsoftware.workflow.Failure
import io.liquidsoftware.workflow.UseCase
import io.liquidsoftware.workflow.UseCaseConfig
import io.liquidsoftware.workflow.UseCaseSummary
import io.liquidsoftware.workflow.useCase
import io.liquidsoftware.workflow.useCaseConfig
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.toJavaDuration
import kotlinx.coroutines.test.runTest

// Recipe: docs/recipes/micrometer.md

class UseCaseMetrics(private val registry: MeterRegistry) {
  fun record(summary: UseCaseSummary) {
    Timer.builder("usecase")
      .tag("usecase", summary.useCaseName)
      .tag("outcome", summary.outcome.name)
      .tag("error", summary.errorType ?: "none")
      .tag("step", summary.stoppedAt ?: "none")
      .register(registry)
      .record(summary.duration.toJavaDuration())

    summary.steps.forEach { step ->
      Timer.builder("usecase.step")
        .tag("usecase", summary.useCaseName)
        .tag("step", step.name)
        .tag("outcome", step.outcome.name)
        .register(registry)
        .record(step.duration.toJavaDuration())
    }

    summary.launchedFailures.forEach { step ->
      registry.counter("usecase.launched.failures", "usecase", summary.useCaseName, "step", step).increment()
    }
  }
}

fun appConfig(registry: MeterRegistry): UseCaseConfig = useCaseConfig {
  onSummary(UseCaseMetrics(registry)::record)
}

data class PlaceOrder(val customerId: String, val total: Long)
data class OrderConfirmation(val orderId: String)

sealed interface OrderError {
  data object LimitExceeded : OrderError
}

fun placeOrder(config: UseCaseConfig): UseCase<PlaceOrder, Failure<OrderError>, OrderConfirmation> =
  useCase("PlaceOrder", config = config) { command ->
    step("check-limit") { ensure(command.total <= 50_000) { OrderError.LimitExceeded } }
    launch("send-receipt") { check(command.total > 1_000) { "receipt service is down" } }
    step("create-order") { OrderConfirmation("o-${command.customerId}") }
  }

class MicrometerRecipeTest {
  @Test
  fun `records a timer per use case outcome and per step`() = runTest {
    val registry = SimpleMeterRegistry()
    val useCase = placeOrder(appConfig(registry))

    val _ = useCase(PlaceOrder("c-1", 1_000))
    val _ = useCase(PlaceOrder("c-2", 2_000))
    val _ = useCase(PlaceOrder("c-3", 99_000))

    val succeeded = registry.get("usecase").tags("usecase", "PlaceOrder", "outcome", "Succeeded").timer()
    val failed = registry.get("usecase").tags("outcome", "Failed", "error", "LimitExceeded", "step", "check-limit").timer()
    assertEquals(2, succeeded.count())
    assertEquals(1, failed.count())
    assertEquals(3, registry.get("usecase.step").tags("step", "check-limit").timers().sumOf { it.count() })
    assertEquals(2, registry.get("usecase.step").tags("step", "create-order").timer().count())
    assertEquals(1.0, registry.get("usecase.launched.failures").tags("step", "send-receipt").counter().count())
  }
}

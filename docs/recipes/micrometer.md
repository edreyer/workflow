# Metrics

One listener times every use case and every step with [Micrometer](https://micrometer.io).

```kotlin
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
```

Add it to the config that your use cases share:

```kotlin
fun appConfig(registry: MeterRegistry): UseCaseConfig = useCaseConfig {
  onSummary(UseCaseMetrics(registry)::record)
}
```

You can now see how long each use case takes, how often it fails, with which error and at which step.

Things to know:

- **The number of tag values stays small** as long as the names of use cases and steps are constants. `errorType` is a class name and never holds data.
- **Listeners run before the caller gets its result.** Micrometer is fast enough for that. Hand slow work to something else.
- **`Cancelled` is not a failure.** It counts callers that gave up, so leave it out of your error rate.

The code is tested in [MicrometerRecipeTest](../../src/test/kotlin/io/liquidsoftware/workflow/docs/MicrometerRecipeTest.kt) with Micrometer 1.17.

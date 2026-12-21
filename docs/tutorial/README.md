# Tutorial

Start with [your first use case](01-first-use-case.md) and build up to a complete checkout. Each chapter adds one idea. For the finished example, jump to [chapter 14](14-putting-it-together.md).

[Run a chapter in this repository](#run-a-chapter-in-this-repository) · [Run in your own project](#run-in-your-own-project)

## Chapters

| # | Chapter | You learn |
| --- | --- | --- |
| 1 | [Your first use case](01-first-use-case.md) | `useCase`, `startWith`, an inline `then`, `result`, and calling a use case. |
| 2 | [Typed errors](02-typed-errors.md) | Sealed error types, `ensure` and `raise`, `Failure.Raised` and `Failure.Unexpected`, and the `errors` mapper. |
| 3 | [Domain functions as steps](03-domain-functions.md) | Business logic in plain Kotlin and Arrow, `context(_: Raise<E>)`, `guard`, and passing dependencies. |
| 4 | [Reusable steps](04-reusable-steps.md) | `workflow(id) { }`, `Nothing` as an error type, running a step on its own, and `mapError`. |
| 5 | [Domain events](05-events.md) | `emit`, `Event` and `BaseEvent`, and reading events in `result` with `lastEvent` and `requireEvent`. |
| 6 | [Conditional steps](06-branching.md) | `thenIf` and `branch`. |
| 7 | [Working on part of the state](07-focused-steps.md) | `then(step, input) { merge }`, `mapInput`, and `mapOutput`. |
| 8 | [Parallel steps](08-parallel-steps.md) | `parallelJoin`, `parallel`, and `ParallelErrorPolicy`. |
| 9 | [Background work](09-launched-work.md) | `thenLaunch`, `awaitLaunched`, launch timeouts, and `LaunchedFailureEvent`. |
| 10 | [Timeouts, retries and fallbacks](10-resilience.md) | `timeout`, `retry` with an Arrow `Schedule`, and `recover`. |
| 11 | [Reusable pipelines](11-sub-pipelines.md) | `pipeline<S, E>()` to share a sequence of steps between use cases. |
| 12 | [Request context](12-context.md) | `WorkflowContext`, `Key`, the correlation ID, and context parameters. |
| 13 | [Logs, summaries and metrics](13-observability.md) | `useCaseConfig`, `onSummary`, `logging { }`, and redacted error messages. |
| 14 | [Putting it together](14-putting-it-together.md) | A complete use case, wiring it into an application, and testing its callers. |

## Run a chapter in this repository

Each chapter links to a complete [Kotlin test file](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/) with its own package and imports. Types such as `OrderError` are local to the chapter, so you can run any chapter independently.

With JDK 25 installed, run the first chapter from the repository root.

```bash
./gradlew test --tests "io.liquidsoftware.workflow.tutorial.ch01.*"
```

The examples use Kotlin [context parameters](https://kotlinlang.org/docs/context-parameters.html), stable since Kotlin 2.4, and [`runTest`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/) from `kotlinx-coroutines-test`.

## Run in your own project

From an empty directory, use Gradle 9.9.4 and a JDK 17 toolchain. This setup uses the published 0.12.1 release. See the [version note](../guide.md#version-note) for differences in timeouts, launch cancellation and event counts.

Create `settings.gradle.kts` with this line.

```kotlin
rootProject.name = "checkout-consumer"
```

Save the following as `build.gradle.kts`.

```kotlin
plugins { kotlin("jvm") version "2.5.0" }

repositories { mavenCentral() }

kotlin { jvmToolchain(17) }

dependencies {
  implementation("io.liquidsoftware:workflow:0.12.1")
  testImplementation(kotlin("test"))
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
  testImplementation("ch.qos.logback:logback-classic:1.6.8")
}

tasks.test { useJUnitPlatform() }
```

Only chapter 12 needs Logback here. It supplies the SLF4J API and a logging provider that preserves the correlation ID in the mapped diagnostic context (MDC). If your tests already have both, keep your provider.

1. Copy [Ch14PuttingItTogether.kt](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/Ch14PuttingItTogether.kt) into `src/test/kotlin/`. Keep its package and imports. The chapter pages show excerpts.
2. Run `gradle test` (or `./gradlew test` with a wrapper). Expect eight tests. Try [tracing a rejected order](14-putting-it-together.md#trace-a-rejection-from-input-to-caller) from input to caller.
3. To run all 44 tests, copy the remaining [chapter files](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/) into the same directory and rerun the command. Open `build/reports/tests/test/index.html` for the results.

The [registration example](../guide.md#register-a-user) needs only the main dependency. When testing a reusable `Workflow` step directly, import `io.liquidsoftware.workflow.invoke`. A `UseCase` needs no such import.

## Further reading

[Workflow in practice](../guide.md) shows how to wire a use case into an application. See [Design guidance](../design-guidance.md) for design decisions, the [reference](../reference.md) for API details and [the rationale](../make-use-cases-explicit.md) for the architecture.

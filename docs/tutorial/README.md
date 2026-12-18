# Tutorial

This tutorial builds one use case, placing an order in an online shop, from a single step up to a pipeline with typed errors, parallel lookups, retries, background work, and metrics. Each chapter adds one idea to what the previous chapters built.

Every example is a test. The code for chapter N lives in [`src/test/kotlin/io/liquidsoftware/workflow/tutorial/`](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/) as `ChNN*.kt`, in its own package, and runs with the build, so the examples always compile against the current API. Each file is self-contained: it declares the types the chapter needs, so a type such as `OrderError` gains and loses cases from one chapter to the next. Open the file next to the chapter to see the imports and the whole program, or run a chapter with:

```bash
./gradlew test --tests "io.liquidsoftware.workflow.tutorial.ch01.*"
```

Domain functions in the examples use Kotlin [context parameters](https://kotlinlang.org/docs/context-parameters.html), which are stable from Kotlin 2.4. Tests use [`kotlinx-coroutines-test`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/) for `runTest`. See [Installation](../../Readme.md#installation) for the dependency.

## Run in your own project

From an empty directory, use Gradle 9.9.4 and a JDK 17 toolchain. This setup uses the published 0.12.1 release. The command above runs against the repository source. See the [version note](../../Readme.md#installation) for differences in timeouts, launch cancellation and event counts.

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

The [registration example](../../Readme.md#quick-example) needs only the main dependency. When testing a reusable `Workflow` step directly, import `io.liquidsoftware.workflow.invoke`. A `UseCase` needs no such import.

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

## The Idea In One Paragraph

A use case is a named value with a typed input, a typed error, and a typed output. Inside it, a pipeline lists the steps in order. Each step takes the current state and returns the next one, and the compiler checks that each step accepts what the previous one produced. Steps call ordinary functions that hold the business logic. The library runs the steps, stops at the first failure, collects domain events, and reports what ran. [Make the Use Cases of Your App Explicit](../make-use-cases-explicit.md) explains why that shape helps.

When you finish, the [Workflow Reference](../reference.md) covers every method in detail, and [Design Guidance](../design-guidance.md) covers how to structure larger applications.

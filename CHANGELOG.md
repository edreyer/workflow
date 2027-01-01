# Changelog

## Unreleased

Breaking. See [the upgrade guide](docs/migrations/0.15.0.md).

- A step whose block returns an `Either` now throws an exception, so a forgotten `bind()` shows up in the first test that runs the step. Before, the use case went on as if the step had worked, and only the summary showed a `Left` as a failed step.
- Added `StepScope`, the type of a step's block. A repository function that declares `context(_: StepScope)` can't be called outside a step, so its work always shows up by name in logs and summaries. Undos have it as their receiver.
- The guide lists [compiler options](docs/guide.md#tell-callers-how-it-can-fail) that fail the build for an `Either` that the code drops before the step returns. It also no longer says that the summary shows every step with a forgotten `bind()` as failed.

## 0.14.0 - 2027-01-01

Breaking: imports change. [The upgrade guide](docs/migrations/0.14.0.md) has a command for that, and shows how to convert a use case. 0.13.0 was never published, so its changes are part of this release.

A simpler way to write use cases:

- `useCase("PlaceOrder") { command -> ... }` now takes a block of ordinary Kotlin. `step("charge-card") { }` names a part of it for logs and summaries and returns its value, so use cases need no state classes, step objects or combinators. Reusable steps are extension functions on `UseCaseScope`. Arrow's typed errors work in and around steps. Import them from `arrow.core.raise.context`, plus `recover` and `retry` from this library.
- `parallel` runs two or three blocks, or one block for each item of a list, at the same time. `concurrency` limits how many items run at once.
- `step(name, undo = { })` undoes finished steps in reverse order when the use case later fails, crashes or is cancelled. `undoOnFailure { }` undoes the steps in its block and drops its events as soon as the block fails, so that a fallback or a retry starts clean. `undoTimeout` in `useCaseConfig` limits how long each undo can take.
- `launch(name, timeout) { }` starts work that the outcome doesn't depend on. Launched work and undos can raise errors of any type, because the errors end only their own step.
- `UseCaseSummary` tells `Succeeded`, `Failed`, `Crashed` and `Cancelled` apart, and listeners now hear about cancelled runs. `failure` holds the raised error or the exception, also for each step, including attempts that `retry` or `recover` handled. A step inside another one has it as its `parent`.
- `useCaseConfig { onEvents { } }` delivers the emitted events once a use case succeeds.
- `WorkflowContext` is renamed to `UseCaseContext`. The old name is deprecated.
- The pipeline DSL (`startWith`, `then`, `result`, `workflow` and the rest) moved to `io.liquidsoftware.workflow.pipeline` and is deprecated. The next release removes it.
- Removed `WorkflowContext.LAUNCHED_FAILURES`, deprecated since 0.11.

Changes to existing pipelines:

- Exceptions are now logged at ERROR with the step that threw and a stack trace, including exceptions in launched work. Before, they left no stack trace anywhere. Exception messages are redacted unless you set `logExceptionMessages(true)` in `useCaseConfig`.
- Failed use cases now log `errorType` and, for step failures, `failedStep` in the default DEBUG finish log. Error messages remain redacted.
- Fixed `UseCaseSummary.eventsCount` undercounting successful branches when a reusable `parallelJoin` failed in `then`, `thenIf` or `branch`. These counts now match an inline join.
- Fixed `thenLaunch` losing the main outcome when a launched step cancelled itself. Child coroutines attached to that step now finish before Workflow collects its events and records the execution. Caller cancellation still propagates.
- Fixed local `withTimeout` failures in `startWith` and `result`. Like named steps, these blocks now report `Failure.Unexpected` to the error mapper and produce a failure summary. Caller cancellation and enclosing deadlines still propagate.
- The API is marked `@MustUseReturnValues`. With Kotlin 2.5 or later, ignoring a `Pipeline`, a step returned by a combinator such as `timeout` or `mapError`, the result of `withErrorMessages()`, the value of a `step` that has no `undo`, or the `Either` a use case or pipeline step returns is a compiler warning.
- Built with Kotlin 2.5.0 and Arrow 2.3.0.1. Consumers need Kotlin 2.4 or later and Java 17 or later.
- Fixed the Javadoc JAR so it contains the generated API documentation.

Documentation:

- A new [README](Readme.md), one [guide](docs/guide.md) and six [recipes](docs/recipes/README.md) replace the tutorial, the reference and the design pages. For the pipeline DSL, see [the 0.12.1 documentation](https://github.com/edreyer/workflow/tree/v0.12.1/docs).

## 0.12.1 - 2026-10-21

Bug fixes. No API changes. See [Upgrading to v0.12.1](docs/migrations/0.12.1.md).

- Added a [tutorial](https://github.com/edreyer/workflow/blob/v0.12.1/docs/tutorial/README.md) in 14 chapters that builds one use case from a single step to retries, parallel work and metrics. Every example is a test under `src/test/kotlin/io/liquidsoftware/workflow/tutorial/`.
- Fixed `retry` and the top-level `parallelJoin` raising errors past an enclosing `mapError`. `step.retry(schedule).mapError { ... }` and `parallelJoin(a, b) { ... }.mapError { ... }` returned the unmapped error, which made an exhaustive `errors` mapper fail with a `ClassCastException`.
- Fixed failure attribution when `mapError` or `recover` wraps a top-level `parallelJoin`: `UseCaseSummary.rootError.workflowId` named the join instead of the branch that failed.
- Added a test that stacks every step combinator on every other, up to three deep, and runs the result under every pipeline method.

## 0.12.0 - 2026-10-20

Additive. See [Upgrading from v0.10 to v0.12](docs/migrations/0.12.0.md).

- Added `Workflow.timeout(duration) { error }`, which fails a step with a typed error when it runs too long.
- Added `Workflow.retry(schedule)`, which runs a step again while an Arrow `Schedule<Failure<E>, *>` allows it. Only the successful attempt's events are kept, and the step is recorded once.
- Added `Workflow.recover { input, error -> }`, which handles a step's raised errors with an output or a new error type. Exceptions are not handled.
- `arrow-resilience` is now an `api` dependency, versioned by the Arrow BOM, because `Schedule` is part of the public API.

## 0.11.0 - 2026-10-20

Additive. Nothing that compiled against 0.10 stops compiling, though two APIs are now deprecated.

- Added `Pipeline.branch(ifTrue, ifFalse) { predicate }`, which runs one of two steps that produce the same next state type.
- Added `Pipeline.then(step, input = { ... }) { output -> ... }`, which runs a step on part of the state and merges its output back into it.
- Added reusable pipelines. `pipeline<S, E>()` starts a sequence of steps outside a use case, and `Pipeline.then(pipeline)` appends it. Its steps keep their own ids.
- Added `Workflow.mapInput` and `Workflow.mapOutput`, next to `mapError`.
- Added `useCaseConfig { launchTimeout(duration) }`, a default timeout for `thenLaunch` calls that pass none. A use case waits for launched work before returning, even when a step fails, so this bounds that wait.
- While a use case runs, `WorkflowContext.CORRELATION_ID` is in the SLF4J MDC as `correlationId`. This adds a dependency on `kotlinx-coroutines-slf4j`.
- `UseCaseSummary.launchedFailures` is now derived from `LaunchedFailureEvent`s.
- Deprecated `WorkflowContext.LAUNCHED_FAILURES`, because the context should hold only what the caller passed. The library still populates it. Read `UseCaseSummary.launchedFailures` or the `LaunchedFailureEvent`s instead. It is removed in 1.0.
- Deprecated `WorkflowExecution.workflowName`, which always equals `workflowId`. It is removed in 1.0.
- Documented that a use case returns only after its `thenLaunch` work finishes, including when a later step fails, and that `timeout` bounds the wait.
- Documented raising a typed error for a step timeout with `withTimeoutOrNull(...) ?: raise(...)`.
- Documented that a use case is not a step, and how to compose use cases instead.
- README now states that this is in-process orchestration, not a durable workflow engine, and has a Testing section.
- Removed the outdated `Workflow Examples.ipynb`, which used the pre-0.10 API.
- Added a GitHub Actions build that checks the ABI and runs the tests on JDK 17 for each pull request, and Dependabot updates.

## 0.10.0 - 2026-10-13

Breaking. See [Migrating to v0.10.0](docs/migrations/0.10.0.md).

- Steps are functions. `Workflow` is now a class the library builds, so users no longer implement it or override `WorkflowStepScope.execute`. Write business logic as ordinary functions (with `context(_: Raise<E>)` when they can fail) and wire them in with `workflow(id) { }` or the new inline `Pipeline.then(id) { }`.
- Added `Pipeline.guard(id) { }`, an inline pass-through check.
- `WorkflowExecution.workflowName` is always the step `id`. It used to be the class name for class-based steps.
- `Event` is a marker interface with no members, so events no longer have to carry an `id` and `timestamp`. `BaseEvent` still provides both, and its constructor accepts your own values for an injected clock or ID generator. `LaunchedFailureEvent` drops its `id` and `timestamp`.
- Removed `WorkflowStepScope.put`. The context is now read-only request metadata (correlation ID, tenant, flags) supplied by the caller. Data a step produces goes in its returned state. Parallel branches and launched work no longer merge context back.
- `useCase` requires a `name`. It used to default to `"UseCase"`, which made logs and summaries from different use cases indistinguishable.
- Replaced the global `useCaseLoggingGlobalConfig { }` with a `UseCaseConfig` value. Build it with `useCaseConfig { }` and pass it as `useCase(name, config = ...)`. `useCaseConfig(base) { }` adjusts an application-wide config for one use case. `clearSummaryListeners()` is removed.
- Errors are your own types. `WorkflowError` and its built-in errors are removed. Steps are `Workflow<I, O, E>` and raise `E`, a pipeline accepts steps whose error type is its own, a subtype, or `Nothing`, and `mapError` adapts a step written for another error type. The `errors` mapper receives a sealed `Failure<E>` (`Raised(error)` or `Unexpected(cause)`), so it can be exhaustive. Without a mapper, a use case returns `Failure<E>`. Thrown exceptions become `Failure.Unexpected`. A use case wired wrongly (a missing `requireEvent`, or a `startWith` that returns an `Either`) fails with `Failure.Unexpected` caused by the new `WorkflowCompositionException`.
- `.logging { failure { } }` receives the `Failure<E>` instead of the mapped error. `RootErrorInfo` replaces `code` with `unexpected`. `LaunchedFailureEvent.message` is the raised error's class name, so it carries no user data.

## 0.9.1 - 2026-10-13

- Arrow (`arrow-core` and the `arrow-stack` platform) is now an `api` dependency. `Either` and `Raise` are part of the public API, but 0.9.0 published Arrow with `runtime` scope, so a consumer that did not declare Arrow itself could not compile against the library.
- A `startWith` block that returns an `Either` now fails the use case with `WorkflowError.CompositionError` telling you to call `.bind()`. Before, the `Either` itself became the first state, which only the next step's types could catch.
- Added `guard(id) { input -> }`, a step that checks its input with `ensure` or `raise` and passes it on unchanged.

## 0.9.0 - 2026-10-12

Breaking release. See [Migrating to v0.9.0 Typed Pipelines](docs/migrations/0.9.0-typed-pipelines.md) for before/after examples of every change.

- Type-safe pipelines: `startWith { }` returns a `Pipeline<I, E, S>`, and `.then`, `.thenIf`, `.parallel`, `.parallelJoin`, `.thenLaunch`, `.awaitLaunched` and `.result` are chained on it. A step that does not accept the current state, or a missing `.result`, is now a compile error instead of a runtime `CompositionError`.
- `Workflow<I, O>` is an interface with a single `suspend fun WorkflowStepScope.execute(input: I): O`. Steps return their state and fail through Arrow's `Raise` (`ensure`, `raise`, `bind()`), emit events with `emit`, and add context with `put`. `workflow(id) { }` builds a step from a lambda. Run a step on its own with `step(input, context)`.
- `startWith` and `.result` blocks are `Raise` scopes too. `.result` receives the typed final state, with `events`, `context`, the full `result`, and `requireEvent<T>()` in scope. This replaces `state<T>()`, `event<T>()` and `UseCaseResultProjection`.
- Errors are no longer wrapped: `ExecutionContextError` and `ChainError` are removed, and mappers receive the raised error. `WorkflowError` is an open interface with `code` and `message`, so applications can raise their own sealed error types. `rootCause()` is deprecated and returns the error unchanged. `CompositionError` no longer carries an exception.
- `parallelJoin` merge functions receive the current state as `this`. The error policy is a named parameter that defaults to `WaitAll`.
- `.parallel(a, b)` replaces `parallel<S> { then(a); then(b) }`. Side-effect steps may return any type.
- Launched work still pending at the end of the pipeline is awaited and merged before `.result`, so its events and failures are no longer dropped. `thenLaunch` takes a `kotlin.time.Duration` timeout.
- `WorkflowContext` uses identity-based `Key<T>("name")` keys that keep generic types; `context[key]`, `with`, `plus` and `WorkflowContext.of(...)` replace `addData`, `get`, `combine` and the string-keyed API. Execution history moved out of the context into `UseCaseSummary.executions`.
- `workflowUseCase`, `WorkflowUseCase`, `UseCaseResult`, `UseCaseEvents` and the `execute*` methods are removed; `useCase` with `.result { }` covers each case.
- Per-use-case logging is chained after `.result` and typed to the final `WorkflowResult<S>` and the mapped error.
- `toSummary` is replaced by `useCaseLoggingGlobalConfig { onSummary { summary -> } }`. `UseCaseSummary.duration` is a monotonic `kotlin.time.Duration`, `RootErrorInfo` gains `code`, and `withErrorMessages()` replaces `includeErrorMessages`. `WorkflowExecution` gains a monotonic `duration`.
- `UseCaseCommand` and `WorkflowState` are deprecated and no longer required. Any type can be input or state.
- Removed the `kotlin-reflect` dependency and reflective input-type discovery (`WorkflowUtils`, `Workflow.inputClass`).
- A step's own timeout (`withTimeout` inside the step) is now a `WorkflowError.ExceptionError` instead of cancelling the use case. Caller cancellation still propagates.
- Parallel branches and launched work only merge the context keys they changed, so a stale copy of an untouched key no longer overwrites a newer value.
- Summaries name the step behind the error that was returned, include events from parallel branches that succeeded before another branch failed, record `thenLaunch` timeouts as failed executions, and still reach listeners when the `errors` mapper throws.
- Published artifacts target Java 17 (bytecode and Gradle `org.gradle.jvm.version` metadata). 0.8.0 declared Java 25, so Gradle projects on Java 17 or 21 could not resolve it. The build itself still uses the JDK 25 toolchain.
- DSL receivers are marked `@WorkflowDsl`, so a nested block cannot silently call a member of an enclosing one.
- `LaunchedFailureEvent.workflowId` names the launched workflow instead of `launched-<index>`.
- `thenLaunch` only reports its own timeout as a timeout; caller cancellation propagates.
- Removed unused runtime dependencies (`jsoup`, `arrow-fx-coroutines`, `arrow-resilience`) and the unused serialization plugin, so consumers no longer pull them in.
- Enabled explicit API mode and Kotlin ABI validation (`api/workflow.api`).
- Tests use `kotlinx-coroutines-test`; the unused kotest dependencies were removed.

## 0.8.0 - 2026-06-28

See [Migrating to v0.8.0 Use Case Logging](docs/migrations/0.8.0-use-case-logging.md).

- Updated Kotlin to 2.4.0.
- Verified the build with the existing Java 25 toolchain.
- Added startup-time `useCaseLoggingGlobalConfig { ... }` for configuring use case invocation log formatting.
- Added `OutcomeStyle` and `DefaultSummaryFields` options for plain/ANSI outcomes and built-in summary fields.
- Added a type-safe per-use-case `logging { ... }` DSL for explicit success and failure log fields.
- Added success log projections from `state<T>()` and `event<T>()`; missing projection data is reported as a logging projection failure without changing the use case result.
- Added failure logging typed to the use case's mapped public error type `E`.
- Preserved safe default logging: command input, workflow state, event payloads, projected output, and error payloads are not logged unless explicitly projected.
- Ensured configured logging fields are evaluated only when debug logging is enabled.
- Reserved built-in log field names (`name`, `outcome`, `durationMs`, `events`, `workflows`) so explicit fields cannot spoof canonical invocation metadata.
- Changed public `useCase` execution to collect detailed workflow results internally so configured logging fields can be emitted without duplicate low-level invocation logs.
- Documented the new logging DSL in the README and reference docs.
- Added a migration guide for adopting v0.8.0 use case logging.
- Updated Arrow to 2.2.3.
- Migration note: ordinary `useCase { ... }` consumers do not need changes; consumers with explicit `UseCaseBuilder<I, O>` extension/helper signatures should update them to include the new error type parameter.

## 0.7.0 - 2026-05-28

See [Migrating from v0.6.0 to v0.7.0](docs/migrations/0.7.0-use-cases.md).

- Replaced the v0.6.0 typed-boundary API with a single callable `UseCase<I, E, O>` model.
- Changed the primary `useCase { ... }` DSL to define public input, workflow steps, error mapping, and output projection in one place.
- Removed the v0.6.0 typed-boundary adapter helpers (`TypedUseCase`, `ContextualTypedUseCase`, `toStateUseCase(...)`, and `toEventUseCase(...)`); boundary mapping now lives in `useCase { ... }` through `startWith`, `errors`, and `result`.
- Added `state<StateType>()` and `event<EventType>()` result sources for explicit state and event projection inside use case definitions.
- Renamed the lower-level workflow-native execution model to `WorkflowUseCase` and exposed it through `workflowUseCase { ... }`.
- Moved workflow-native execution methods such as `executeDetailed(...)`, `executeProjected(...)`, `executeForEvent(...)`, and `executeForState(...)` onto `WorkflowUseCase`; application-facing `UseCase<I, E, O>` values are invoked directly.
- Fixed `thenLaunch` so launched side-effect workflows run concurrently with subsequent steps until `awaitLaunched()` drains them.
- Changed `toSummary` to redact root error messages by default, while preserving safe domain error codes and allowing explicit opt-in with `includeErrorMessages = true`.
- Added a migration guide for upgrading v0.6.0 typed-boundary use cases to the new primary use case DSL.

## 0.6.0 - 2026-03-14

- Added `TypedUseCase` and `ContextualTypedUseCase` for exposing workflow-backed application/module use cases without repetitive adapter classes.
- Added `UseCase.toStateUseCase(...)` overloads for raw and mapped error handling with explicit input/output adaptation.
- Added `UseCase.toEventUseCase(...)` overloads for raw and mapped error handling with event-based projection semantics aligned with `executeForEvent(...)`.

## 0.5.0 - 2026-03-09

- Added `UseCaseResult` to preserve final state, emitted events, and execution context for successful use case execution.
- Added `UseCase.executeDetailed(...)`, `executeProjected(...)`, `executeForEvent(...)`, and `executeForState(...)` to make the library easier to use at application boundaries.
- Added `WorkflowError.DomainError` for structured domain/business failures without flattening everything into `ExecutionError`.
- Added `BaseEvent` as a convenience base type with generated `id` and `timestamp`.
- Extended telemetry helpers so `toSummary(...)` works directly with detailed use case results and derives context/execution data from the result when available.
- Preserved backwards compatibility for existing direct `UseCase` subclasses by adapting legacy `execute(...)` implementations through `EventOnlyState`.

## 0.4.0 - 2026-01-13

- Added telemetry helpers (`UseCaseSummary`, `toSummary`) for consistent logging/metrics of use case results.
- Added `LaunchedFailureEvent` emission on launched side-effect failures/timeouts; failure data surfaces via events/context.

## 0.3.0 - 2026-01-13

- Added `thenLaunch` (fire-and-forget side-effect workflows with optional timeout) and `awaitLaunched` to drain launched work and merge their metadata without failing the chain; failures are surfaced via `LaunchedFailureEvent` and context data.

## 0.2.2 - 2026-01-13

- Added top-level DSL `parallelJoin(...)` overloads so joins can be declared directly (no `then(...)` wrapper); README and examples updated accordingly.

## 0.2.1 - 2026-01-13

- Added an explicit input-type hint on `Workflow` and propagate it through `parallelJoin` to prevent runtime composition errors while keeping inference-friendly usage.
- Removed redundant variance projections in `parallelJoin` internals (compiler warning cleanup).

## 0.2.0 - 2026-01-12

### Added
- `parallelJoin` overloads (2-8) with a typed merge function and DSL helpers.
- `ParallelErrorPolicy` to choose between wait-all and fail-fast join behavior.
- Pricing example using `parallelJoin` in `OrderProcessingWorkflow` and README snippets.
- Gradual state-passing workflow DSL anchored by `WorkflowState`, `UseCaseEvents`, `startWith { ... }`, `then`, `thenIf`, and `parallel`.

### Changed
- `WorkflowInput` is now a regular interface (no longer sealed) to allow external implementations.
- `Workflow.execute` avoids double-wrapping `ExecutionContextError` values.
- Removed the auto-mapping helpers and accompanying primers in favor of explicit state transitions and typed inputs/outputs for every workflow.
- `WorkflowResult` is generic over a `WorkflowState`, adds `mergePrevious`, and now flows through `WorkflowStep`.

### Documentation
- Added `parallelJoin` usage to README core DSL docs, basic example, and best-practices parallel section.

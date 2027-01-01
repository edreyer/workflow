# Guide

This page covers everything the library does. Read the first two sections, then look up the rest when you need it. The examples are parts of [one test file](../src/test/kotlin/io/liquidsoftware/workflow/docs/GuideTest.kt), which has the domain classes and the imports.

1. [Write a use case](#write-a-use-case)
2. [Tell callers how it can fail](#tell-callers-how-it-can-fail)
3. [Choose, loop, finish early and share steps](#choose-loop-finish-early-and-share-steps)
4. [Do things at the same time](#do-things-at-the-same-time)
5. [Limit, retry and undo](#limit-retry-and-undo)
6. [Publish events](#publish-events)
7. [See what happened in production](#see-what-happened-in-production)
8. [Test](#test)

To set up a project, follow the [README](../Readme.md#try-it). Some examples also use `kotlinx-coroutines-core`.

## Write a use case

`useCase` takes a name and a block. The block gets the input, and its last line is the output.

```kotlin
fun placeOrder(catalog: Catalog, orders: Orders): UseCase<PlaceOrder, Failure<OrderError>, OrderDto> =
  useCase("PlaceOrder") { command ->
    ensure(command.items.isNotEmpty()) { OrderError.EmptyOrder }
    val price = step("price-items") { catalog.price(command.items) }
    val order = OrderDto(command.orderId, price)
    step("save-order") { orders.save(order) }
    order
  }
```

`step` runs its block and returns the block's value. The name shows up in logs and summaries, so give a step to each part that talks to another system or that you'd want to find in a log. Everything else can stay a plain line of code. Names are for humans and dashboards: keep them constant, and leave user data out.

Every value stays in scope until the block ends. When only one step needs a value, such as a raw password, create it inside that step: `val hash = step("hash-password") { hasher.hash(RawPassword.from(command.password)) }`.

Build each use case once, at startup, and call it like a function:

```kotlin
val result: Either<Failure<OrderError>, OrderDto> = placeOrder(command)
```

If your dependency injection container wants a class for each use case, delegate to the function:

```kotlin
class PlaceOrderUseCase(catalog: Catalog, orders: Orders) :
  UseCase<PlaceOrder, Failure<OrderError>, OrderDto> by placeOrder(catalog, orders)
```

A use case decides what happens and in which order. Keep the rules themselves, such as how a price is calculated, in domain functions and classes that don't know this library. When one step must not run before another, let it need a value that only the other one returns. If `payments.charge` takes a `StockReservation`, nobody can charge a card before reserving the stock.

## Tell callers how it can fail

Describe the failures a caller should handle as a sealed type of your own.

```kotlin
sealed interface OrderError {
  data object EmptyOrder : OrderError
  data object UnknownCustomer : OrderError
  data object UnknownCoupon : OrderError
  data class OutOfStock(val sku: String) : OrderError
  data class PaymentFailed(val error: PaymentError) : OrderError
}
```

The use case block can use [Arrow's typed errors](https://arrow-kt.io/learn/typed-errors/working-with-typed-errors/). `raise(error)` stops the use case with that error. So do `ensure(condition) { error }`, `ensureNotNull(value) { error }`, and `bind()` on an `Either`. Domain functions raise errors too, by asking for a `Raise` in their context:

```kotlin
class Customers(private val known: Map<String, Customer>) {
  context(_: Raise<OrderError>)
  suspend fun find(id: String): Customer = ensureNotNull(known[id]) { OrderError.UnknownCustomer }
}
```

If a function returns an `Either`, call `bind()` inside the step: `step("save-order") { orders.save(order).bind() }`. A step whose block returns an `Either` throws an exception, so the first test that runs the step shows a forgotten `bind()`.

Workflow can't see an `Either` that the code drops before the step returns. That happens in the middle of a block, and also when the step is the last line of a use case that returns `Unit`. The error is then ignored, and the step counts as succeeded. These compiler options make that fail the build, and leave other warnings alone:

**build.gradle.kts**

```kotlin
kotlin {
  compilerOptions {
    freeCompilerArgs.addAll(
      "-Xreturn-value-checker=full",
      "-Xwarning-level=RETURN_VALUE_NOT_USED:error",
      "-Xwarning-level=RETURN_VALUE_NOT_USED_COERCION:error",
    )
  }
}
```

They report every result that your code ignores, not only an `Either`. To ignore one on purpose, write `val _ = ...`, or mark the function with `@IgnorableReturnValue`, as `chargeCard` does below. Kotlin calls the options experimental, so a new version can change them. Functions that raise their errors need none of this, because they have no `bind()` to forget.

The imports are the same in use cases and in your own functions. Take `raise`, `ensure`, `bind`, `withError` and the rest from `arrow.core.raise.context`. Take `recover` and `retry` from `io.liquidsoftware.workflow`, because Arrow doesn't have them there. The functions of the same names in `arrow.core.raise` are for code that extends `Raise`. Where one of them doesn't fit, the code doesn't compile.

Callers get a `Failure<OrderError>`: either `Raised`, with your error, or `Unexpected`, with an exception. Pass a function as `errors` to turn it into what your callers understand. The compiler checks that it covers every case.

```kotlin
fun toApiError(failure: Failure<OrderError>): ApiError = when (failure) {
  is Failure.Raised -> when (failure.error) {
    OrderError.EmptyOrder -> ApiError(400, "empty-order")
    OrderError.UnknownCustomer -> ApiError(404, "unknown-customer")
    OrderError.UnknownCoupon -> ApiError(400, "unknown-coupon")
    is OrderError.OutOfStock -> ApiError(409, "out-of-stock")
    is OrderError.PaymentFailed -> ApiError(402, "payment-failed")
  }
  is Failure.Unexpected -> ApiError(500, "internal")
}
```

```kotlin
fun placeOrder(catalog: Catalog, customers: Customers): UseCase<PlaceOrder, ApiError, OrderDto> =
  useCase("PlaceOrder", errors = ::toApiError) { command ->
```

Throw exceptions for bugs and outages only. They stop the use case too, and they are [logged for you](#see-what-happened-in-production).

To handle an error inside the use case, use `recover`. Here, a coupon that doesn't work gives no discount:

```kotlin
val discount = recover({ step("apply-coupon") { catalog.discount(command.coupon.orEmpty(), price) } }) { _: OrderError -> 0L }
```

`recover` leaves exceptions alone, so a bug never turns into a fallback. To handle an exception, catch its own type, such as `IOException`. `catch (e: Exception)` and `runCatching` also catch the errors you raise and the caller's cancellation, because both travel as exceptions.

To report every problem at once, as a form needs, use Arrow's `zipOrAccumulate`. It runs all of its blocks and raises a list of their errors, which `withError` turns into one error of yours:

```kotlin
val signup = withError({ problems: NonEmptyList<Problem> -> SignupError.Invalid(problems) }) {
  zipOrAccumulate({ validEmail(form.email) }, { validPhone(form.phone) }, ::Signup)
}
```

When a use case raises no errors at all, the compiler can't tell what its error type is. Write `useCase<_, Nothing, _>("Name") { ... }`.

## Choose, loop, finish early and share steps

A use case is Kotlin code, so use `if`, `when`, `for` and `return`:

```kotlin
useCase("PlaceOrder", errors = ::toApiError) { command: PlaceOrder ->
  val existing = step("find-order") { orders.find(command.orderId) }
  if (existing != null) return@useCase existing

  val customer = step("load-customer") { customers.find(command.customerId) }
  val price = step("price-items") { catalog.price(command.items) }
  val total = when {
    customer.member -> step("member-discount") { price * 9 / 10 }
    command.coupon != null -> step("apply-coupon") { price - catalog.discount(command.coupon, price) }
    else -> price
  }
  chargeCard(payments, command, total)
  OrderDto(command.orderId, total).also { step("save-order") { orders.save(it) } }
}
```

`chargeCard` is a function that several use cases share. It extends `UseCaseScope`, which has `step` and everything else a use case can do:

```kotlin
@IgnorableReturnValue
context(_: Raise<OrderError>)
suspend fun UseCaseScope.chargeCard(payments: Payments, command: PlaceOrder, total: Long): String =
  step("charge-card") {
    withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, total) }
  }
```

`payments.charge` raises a `PaymentError`. Arrow's `withError` turns it into an error of this use case. Do that inside the step, or the [summary](#see-what-happened-in-production) can't tell that the use case stopped there.

Nothing stops a use case from calling a repository outside a step, where no log or summary names the work. To make the compiler insist on a step, let the repository ask for a `StepScope`, which only the block of a step has:

```kotlin
class CustomerStore(private val rows: Map<String, Customer>) {
  context(_: StepScope)
  suspend fun find(id: String): Customer? = rows[id]
}
```

Now `step("load-customer") { customers.find(id) }` compiles, and `customers.find(id)` outside a step doesn't. Launched blocks and undos count as steps. Your own functions that call the repository ask for a `StepScope` too.

A use case can also call another one, in a step: `priceOrder(command, context).bind()`. That's a run of its own, with its own summary. Once it has succeeded, a later failure in the outer use case doesn't undo its steps.

## Do things at the same time

`parallel` runs two or three blocks at once and returns their values. It also runs a block for each item of a list. Put the work inside steps, as here. Without a step, nothing about it is recorded, and an `Either` that you forget to `bind()` goes unnoticed.

```kotlin
val (customer, price) = parallel(
  { step("load-customer") { customers.find(command.customerId) } },
  { step("price-items") { catalog.price(command.items) } },
)
parallel(command.items) { item -> step("reserve-stock") { stock.reserve(item) } }
```

To spare a connection pool or a slow service, limit how many items run at once: `parallel(command.items, concurrency = 8) { ... }`.

If one block fails, the others finish first, and then the use case fails with the first error in the order you wrote them. To cancel the others right away, pass `policy = ParallelErrorPolicy.FailFast`. Choose that only when stopping halfway is harmless.

`launch` starts a step that the outcome doesn't depend on:

```kotlin
launch("send-receipt", timeout = 5.seconds) { mailer.sendReceipt(customer.email, order) }
```

If it fails or runs out of time, the use case still succeeds, and the [summary](#see-what-happened-in-production) lists the step in `launchedFailures`. An error ends only this step, so the block can raise errors of any type. The use case returns only when launched work has finished, so set a `timeout`, or a `launchTimeout` for all use cases in the config. Work that must happen, or that takes long, belongs in a queue or an [outbox](recipes/transactions.md#tell-other-systems).

## Limit, retry and undo

Time limits come from coroutines, and retries use Arrow's schedules. `undo` is part of `step`.

```kotlin
private val whenUnavailable = Schedule.exponential<PaymentError>(100.milliseconds)
  .and(Schedule.recurs(2))
  .doWhile { error, _ -> error == PaymentError.Unavailable }

@IgnorableReturnValue
context(_: Raise<OrderError>)
suspend fun UseCaseScope.chargeCard(payments: Payments, command: PlaceOrder, total: Long): String =
  step("charge-card", undo = { chargeId -> payments.refund(chargeId) }) {
    withError(OrderError::PaymentFailed) {
      retry(whenUnavailable) {
        withTimeoutOrNull(2.seconds) { payments.charge(command.orderId, command.cardToken, total) }
          ?: raise(PaymentError.Unavailable)
      }
    }
  }
```

**Time limits.** `withTimeoutOrNull` returns `null` when time is up, and `?: raise(...)` turns that into an error of yours. With `withTimeout`, it's an exception.

**Retries.** `retry` runs its block again when the block raises an error and the schedule allows it. Around a step, each attempt is recorded. Inside a step, as here, the step is recorded once. A timeout doesn't tell you whether the payment went through, so pass a key that lets the provider recognize a repeated request, such as the order ID. To retry on an exception, use Arrow's other `retry`, from `arrow.resilience`, and name the exception's type: `Schedule.recurs<IOException>(2).retry { ... }`.

**Undo.** When the use case fails, crashes or is cancelled after a step has succeeded, the step's `undo` runs with the value the step returned. Undos run one at a time, last step first. An undo can raise errors of any type. If one fails, that's logged and the others still run. The caller waits for them, even after it has given up, so set an `undoTimeout` in the config if an undo could hang.

```kotlin
val price = step("price-items") { catalog.price(command.items) }
parallel(command.items) { item ->
  step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(item) }
}
chargeCard(payments, command, price)
val order = OrderDto(command.orderId, price)
step("save-order") { orders.save(order) }
```

If `save-order` throws, the card is refunded and then the stock released. Two limits to know:

- A step that fails isn't undone, even if it did part of its work. That includes a payment that timed out. Let the step clean up after itself, or check later.
- Undo runs in this process. If the process dies, nothing is undone. When that matters, record what you're about to do and have a job check it.

An error you handled with `recover` undoes nothing, because the use case goes on. When the fallback should start clean, put the first attempt in `undoOnFailure`:

```kotlin
val status = recover({
  undoOnFailure {
    parallel(command.items) { item ->
      step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(item) }
    }
    "ready to ship"
  }
}) { _: OrderError -> "back-ordered" }
```

If one item is sold out, the others are released before the order becomes a back order. If the use case fails later, the reservations of a successful attempt are undone as usual. `undoOnFailure` also works inside `retry`, so that each attempt cleans up after itself.

For changes in one database, use [a transaction in one step](recipes/transactions.md) instead.

## Publish events

`emit` records that something happened in the domain. Any class can be an event if it implements `Event`.

```kotlin
emit(OrderPlaced(order.orderId, order.total))
```

After the use case succeeds, `onEvents` in the config receives all of its events, in order. A use case that fails publishes nothing. Neither does an `undoOnFailure` block that fails, even when the use case goes on and succeeds.

```kotlin
fun appConfig(bus: EventBus, metrics: Metrics): UseCaseConfig = useCaseConfig {
  onEvents { events -> events.forEach { bus.publish(it) } }
  onSummary { summary -> metrics.record(summary) }
  launchTimeout(10.seconds)
}
```

Pass the config to each use case: `useCase("PlaceOrder", config = config) { ... }`. The caller waits while events are delivered. If a listener throws, that's logged, and the result stays the same. An event is lost if the process dies before it is delivered. When you can't accept that, [save it with your data](recipes/transactions.md#tell-other-systems).

## See what happened in production

**Exceptions** are logged at ERROR by `io.liquidsoftware.workflow.UseCase`, with the step and the stack trace:

```text
UseCase crashed name=PlaceOrder step=save-order
java.sql.SQLException (message redacted)
    at com.example.Orders.save(Orders.kt:31)
```

Exception messages can hold user data, so they are left out. If yours are safe, set `logExceptionMessages(true)` in the config. Exceptions that don't change the result, such as in launched work or an undo, are logged too. Errors you raise are part of normal operation and aren't logged, unless an undo raises one. Then the log has its class name. Exceptions that your own code catches or retries aren't logged either, but the summary still lists those steps as `Crashed`.

**Every run** is logged at DEBUG:

```text
UseCase finished name=PlaceOrder outcome=failed durationMs=48 steps=3 events=0 stoppedAt=charge-card errorType=PaymentFailed
```

Add your own values with `logField("items", command.items.size)`. The log contains no other data of yours.

**Summaries** hold the same facts for your metrics or tracing. `onSummary` gets a `UseCaseSummary` for each run:

| Property | What it tells |
|---|---|
| `outcome` | `Succeeded`, `Failed` (you raised an error), `Crashed` (an exception) or `Cancelled` (the caller gave up) |
| `duration`, `steps` | How long the use case and each of its steps took, and how each step ended. A step inside another one has that step's `StepRun` as its `parent`, whose time includes it. |
| `stoppedAt`, `errorType` | The step where it stopped, and the class name of the error or exception |
| `failure` | The error or exception itself, which can hold user data |
| `launchedFailures` | Names of launched steps that failed or ran out of time |
| `eventsCount`, `logFields`, `correlationId` | What the names say |

Each step in `steps` has its own `failure` and `errorType`, also when `retry` or `recover` handled the error and the use case went on. One case is missing: when you put Arrow's `withError` or `either` around a step, only that handler sees the step's error. Put them inside the step instead, as in `chargeCard` above.

The [metrics recipe](recipes/micrometer.md) has a complete listener.

**One request** is easier to follow when each log line has its ID. Pass it as you call the use case:

```kotlin
placeOrder(command, UseCaseContext.of(UseCaseContext.CORRELATION_ID to requestId))
```

While the use case runs, the ID is in the logging context (SLF4J's MDC) as `correlationId`, also on other threads. You can pass other metadata with a `Key` of your own and read it with `context[key]`. What the use case works on belongs in its input.

## Test

Call the use case with fakes for its services, and check the result and what the fakes were asked to do. Pass a config with a listener if you want to check where it stopped.

```kotlin
@Test
fun `a failed save refunds the charge`() = runTest {
  val payments = Payments()
  val summaries = mutableListOf<UseCaseSummary>()
  val config = useCaseConfig { onSummary { summaries += it } }
  val placeOrder = Undo.placeOrder(Catalog(), Stock(), payments, Orders(down = true), config)

  assertIs<Failure.Unexpected>(placeOrder(order).leftOrNull())
  assertEquals(emptyMap(), payments.charges)
  assertEquals("save-order", summaries.single().stoppedAt)
}
```

To test a listener, give it to a use case that ends the way you want to check:

```kotlin
@Test
fun `failures are counted by error type`() = runTest {
  val metrics = FailureCounter()
  val config = useCaseConfig { onSummary { metrics.record(it) } }
  val soldOut = useCase<Unit, OrderError, Unit>("PlaceOrder", config = config) { raise(OrderError.OutOfStock("lamp")) }

  val _ = soldOut(Unit)
  assertEquals(mapOf("OutOfStock" to 1), metrics.failures)
}
```

Domain functions that raise errors need no use case. Arrow's `either` runs them:

```kotlin
assertEquals(Either.Left(OrderError.UnknownCustomer), either<OrderError, _> { customers.find("eve") })
```

A function that asks for a `StepScope` needs a step in its test as well:

```kotlin
val find = useCase<String, Nothing, Customer?>("test") { id -> step("find") { customers.find(id) } }

assertEquals(Either.Right(ada), find("ada"))
```

Code that calls a use case can be tested with a lambda in its place:

```kotlin
val outOfStock = UseCase<PlaceOrder, ApiError, OrderDto> { _, _ -> Either.Left(ApiError(409, "out-of-stock")) }
```

`runTest` skips waiting, so time limits and retries take no real time.

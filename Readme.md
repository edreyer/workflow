# UseKase

> **Write each thing your application does as one Kotlin function that you can read from top to bottom.**

UseKase is a small Kotlin library for the use cases of an application: place an order, register a user, cancel a subscription. You write the steps in the order they happen. The library adds typed errors, undo, parallel work and a report of every run.

[See it in code](#one-use-case-one-function) · [What you get](#what-you-get) · [Try it](#try-it) · [Guide](docs/guide.md)

## Where does "place an order" live in your code?

In many applications, nowhere in particular. `OrderService` checks the price, calls `StockService`, which calls `PaymentService`, which calls back to save the order. Each service holds a piece of many use cases, and no file holds a whole one. The use case is *implicit*: you find out what it does by following calls, and changing one service can break use cases you didn't know it was part of.

![On the left, the steps of three use cases are scattered over six services, connected by tangled lines. On the right, each use case lists its own steps in order and calls services that don't call each other.](assets/implicit-vs-explicit.svg)

UseKase makes the use case *explicit*. It gets a name and a function of its own, which decides what happens and in which order. Services don't need to know about one another, which [makes them simpler too](#your-services-get-simpler-too). Your list of use cases becomes a table of contents for the application.

## One use case, one function

Here is a use case as a service method.

```kotlin
suspend fun placeOrder(command: PlaceOrder): OrderDto {
  // PricingService → CatalogService
  //                → DiscountService → CustomerService (throws when the customer is unknown)
  val total = pricingService.total(command.customerId, command.items)

  // PaymentService → CustomerService (loads the same customer again)
  //                → CardGateway (throws when the card is declined)
  paymentService.charge(command.orderId, command.customerId, command.cardToken, total)

  val order = OrderDto(command.orderId, total)
  orderRepository.save(order) // if this throws, the customer has paid for nothing
  return order
}
```

It looks like one function, but most of the use case is somewhere else: services call services, which call more services. The comments show what you only learn by opening each of them. Nothing here tells you that members pay less, because that rule is two calls away, in `DiscountService`. The signature doesn't say that a card can be declined, a failed save leaves a charge behind, and when it fails in production the log won't say which part failed.

Here it is with UseKase. Every decision is in the function, including the member discount, and each step calls one service that calls no others.

```kotlin
useCase("PlaceOrder") { command: PlaceOrder ->
  val customer = step("load-customer") { customers.find(command.customerId) }
  val price = step("price-items") { catalog.price(command.items) }
  val total = if (customer.member) price * 9 / 10 else price
  step("charge-card", undo = { chargeId -> payments.refund(chargeId) }) {
    withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, total) }
  }
  val order = OrderDto(command.orderId, total)
  step("save-order") { orders.save(order) }
  order
}
```

It's still ordinary Kotlin, with no annotations, generated code or framework. Use `if`, `for` and `return` as you always do, and wrap the parts that matter in a named `step`.

### Your services get simpler too

A service that calls other services has two jobs: its own, and coordinating theirs. When the use case does the coordinating, those dependencies go away, and each function in a service can follow the single responsibility principle. Compare the two versions above:

| Services that call services | Services that a use case calls |
|---|---|
| `PricingService.total` looks up prices, then has `DiscountService` find the customer and apply the discount | `catalog.price` adds up prices |
| `PaymentService.charge` loads the customer, then charges the card | `payments.charge` charges the card |
| To test a charge, you also set up a customer | To test a charge, you pass a card token and an amount |
| A change to `CustomerService` can break pricing and payments | A change to `customers` affects only the use cases that call it |

Small functions like these are also easier to reuse, because calling one doesn't set off work you didn't ask for.

## What you get

### Failures the compiler knows about

The use case above is a `UseCase<PlaceOrder, Failure<OrderError>, OrderDto>`. Calling it returns an [Arrow](https://arrow-kt.io) `Either`, so the caller has to deal with a declined card to get at the order. Add a new error, and the compiler points to every `when` that has to handle it:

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

### Undo when a later step fails

Write how to undo a step next to the step itself. If the use case later fails, crashes or is cancelled, the finished steps are undone, last one first. In the code above, a failed save refunds the charge. With a stock reservation as well, it looks like this:

![Price items, reserve stock and charge card succeed. Save order fails. The card is then refunded, the stock is released, and the caller gets the failure.](assets/undo.svg)

### A report of every run

Because steps have names, UseKase can tell you what each run did: how it ended, how long each step took, and where it stopped. Here is one run, drawn from the facts in its `UseCaseSummary`. The library gives you the data, and you send it to your own metrics or tracing.

![A timeline of one PlaceOrder run of 262 ms. Two steps load data at the same time, charging the card takes 130 ms, and the receipt is sent last.](assets/run-timeline.svg)

Each run is also one log line at DEBUG level. Here is one that failed:

```text
UseCase finished name=PlaceOrder outcome=failed durationMs=48 steps=3 events=0 stoppedAt=charge-card errorType=PaymentFailed
```

### Parallel steps without the plumbing

```kotlin
val (customer, price) = parallel(
  { step("load-customer") { customers.find(command.customerId) } },
  { step("price-items") { catalog.price(command.items) } },
)
```

### And the rest

| You want to | UseKase has |
|---|---|
| Send a receipt without risking the order | [`launch`](docs/guide.md#do-things-at-the-same-time): if it fails, the use case still succeeds, and the summary says so |
| Tell the rest of the application what happened | [`emit`](docs/guide.md#publish-events): events go out only if the use case succeeds |
| Survive a service that is down for a moment | [Retries and time limits](docs/guide.md#limit-retry-and-undo) around or inside any step |
| Continue with a fallback | [`recover`](docs/guide.md#tell-callers-how-it-can-fail) for the errors you declared. Exceptions still stop the use case, so a bug never turns into a fallback |
| Keep user data out of your logs | [Exception messages are left out](docs/guide.md#see-what-happened-in-production) unless you ask for them |
| Follow one request through the logs | [A correlation ID](docs/guide.md#see-what-happened-in-production) in the logging context, also on other threads |
| Test the business logic | [Call the function with fakes](docs/guide.md#test). There is no container to start |

UseKase fits into [Ktor](docs/recipes/ktor.md), [Spring Boot](docs/recipes/spring.md) and [Java](docs/recipes/java.md) applications, and you can adopt it one use case at a time. It runs inside one process: it doesn't store progress or resume after a restart. If you need that, use a workflow engine.

## Try it

You need Kotlin 2.4 and Java 17, or later. Create three files.

**settings.gradle.kts**

```kotlin
rootProject.name = "first-use-case"
```

**build.gradle.kts**

```kotlin
plugins {
  kotlin("jvm") version "2.5.0"
  application
}

repositories { mavenCentral() }
dependencies {
  implementation("io.liquidsoftware:usekase:0.15.0")
  runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
}

kotlin { jvmToolchain(17) }
application { mainClass.set("MainKt") }
```

**src/main/kotlin/Main.kt**

```kotlin
import arrow.core.raise.context.ensure
import io.liquidsoftware.usekase.useCase

data class Order(val books: Int)
data class Quote(val totalCents: Long)
data object NoBooks

val quoteOrder = useCase("QuoteOrder") { order: Order ->
  ensure(order.books > 0) { NoBooks }
  val books = step("price-books") { order.books * 1_500L }
  val shipping = step("price-shipping") { 500L }
  Quote(books + shipping)
}

suspend fun main() {
  println(quoteOrder(Order(2)))
  println(quoteOrder(Order(0)))
}
```

Run `gradle -q run`.

**Output**

```text
Either.Right(Quote(totalCents=3500))
Either.Left(Raised(error=NoBooks))
```

## Learn more

- [Guide](docs/guide.md): everything the library does, in one page.
- [Recipes](docs/recipes/README.md): Ktor, Spring Boot, transactions, metrics, Java callers and input validation.
- [Upgrade to 0.15.0](docs/migrations/0.15.0.md) and [release notes](CHANGELOG.md). Up to 0.14.0, this library was called Workflow.

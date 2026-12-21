# Workflow

Workflow makes your application's use cases explicit in Kotlin. Define each business operation in one place as a sequence of typed steps.

## Quick example

A book costs 1,500 cents. Shipping adds 500 cents per order. An order for zero books should fail before pricing or shipping.

```kotlin
import arrow.core.raise.ensure
import io.liquidsoftware.workflow.useCase

data class Order(val books: Int)
data class Quote(val totalCents: Long)
data object InvalidQuantity

val quote = useCase<Order, InvalidQuantity, Quote>("QuoteOrder") {
  startWith { order ->
    ensure(order.books > 0) { InvalidQuantity }
    order.books
  }
    .then("price-books") { count -> count * 1_500L }
    .then("add-shipping") { subtotal -> subtotal + 500L }
    .result { cents -> Quote(cents) }
}

suspend fun main() {
  println(quote(Order(2)))
  println(quote(Order(0)))
}
```

`startWith` checks the input. Each `then` receives the previous result. The final `result` turns cents into a `Quote`. If the quantity check fails, both steps are skipped.

[Run this example](#installation)

## Why Workflow?

An **implicit use case** is one you have to piece together from calls scattered across controllers, service classes and repositories. Each class can be easy to read while the business rules that connect them are hard to find.

For example, the bookstore must **confirm that the books are in stock before charging the customer**.

An **explicit use case** puts that rule in one place. In [the Kotlin code for `ProcessOrder`](docs/make-use-cases-explicit.md#example), `checkInventory` runs before `capturePayment`. If a book is out of stock, checkout stops without calling the payment service.

**Check stock → Take payment → Prepare shipment**

Workflow runs inside one request. It doesn't persist work or resume after a restart.

## Catch mistakes before the first request

- **At compile time**, Kotlin checks that the steps fit together and the use case returns its declared result type. Payment requires an `InStockOrder`. Remove the inventory check and checkout won't compile.
- **When you build the use case**, Workflow rejects invalid settings such as a zero or negative [timeout on the payment step](docs/tutorial/10-resilience.md#three-combinators). Build your use cases at application startup to catch these mistakes before accepting traffic.
- **In tests**, run a step in isolation or [verify that a sold-out item means zero payment attempts](src/test/kotlin/io/liquidsoftware/workflow/OrderProcessingExampleTest.kt).

## The Unhappy Path of Use Case Execution

*When a step fails, how can you tell what ran and where the use case stopped?*

One [`onSummary` listener](docs/tutorial/13-observability.md#summaries) receives the outcome and timing of every step that ran. Compare two runs of [the same checkout](src/test/kotlin/io/liquidsoftware/workflow/OrderProcessingExampleTest.kt). The caller supplies the correlation IDs. Timings are illustrative.

| `ProcessOrder` | Approved (`req-101`) | Declined (`req-102`) |
|---|---|---|
| Caller receives | `OrderReceipt` | `ApiError(402, "payment-declined")` |
| Total duration | 325 ms | 254 ms |
| Inventory check | Passed | Passed |
| Payment | Succeeded in 151 ms | Failed in 153 ms |
| Shipment and confirmation | Both ran | Neither ran |
| Events emitted | 4 | 1 |

For `req-102`, the caller gets a public error. The summary identifies the original error type and the step that raised it.

    rootError = RootErrorInfo(type=PaymentDeclined, unexpected=false, message=null, workflowId=capture-payment)

`unexpected=false` tells you the payment step raised a typed error. Workflow redacts the message by default. Keep customer data out of step names.

## Installation

Save the [quote example](#quick-example) as `src/main/kotlin/Main.kt`.

In an existing Kotlin/JVM app with Maven Central, add `implementation("io.liquidsoftware:workflow:0.12.1")` to `dependencies` and run `main` in your IDE. Use Kotlin 2.4+ and Java 17+. The example uses [0.12.1 from Maven Central](https://central.sonatype.com/artifact/io.liquidsoftware/workflow). Linked guides also cover [changes on `main`](docs/guide.md#version-note).

For a new project, use Gradle 9.9.4 and JDK 17. Create these two files alongside the `src` directory.

**settings.gradle.kts**

```kotlin
rootProject.name = "first-order"
```

**build.gradle.kts**

```kotlin
plugins {
  kotlin("jvm") version "2.5.0"
  application
}

repositories { mavenCentral() }
dependencies {
  implementation("io.liquidsoftware:workflow:0.12.1")
  runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
}

kotlin { jvmToolchain(17) }
application { mainClass.set("MainKt") }
```

The sample uses a console logger. Keep your own logging provider if you already have one.

Run `gradle -q run` from the project directory, or `./gradlew -q run` with a Gradle wrapper.

```text
Either.Right(Quote(totalCents=3500))
Either.Left(Raised(error=InvalidQuantity))
```

Arrow's `Either` carries a successful quote on the right or a failure on the left. Try changing `Order(2)` to `Order(3)`. The first total becomes 5,000 cents.

## What should I extract?

| I want to… | Use |
|---|---|
| Give a caller one operation | `UseCase<Input, PublicError, Output>` |
| [Test or reuse one step](docs/tutorial/04-reusable-steps.md) | `Workflow<Input, Output, StepError>` |
| [Share several steps](docs/tutorial/11-sub-pipelines.md) | `Pipeline<StartState, FlowError, EndState>` |

Only `Workflow` puts its error last. The `useCase` builder takes `InvalidQuantity` as the domain error. The resulting callable is a `UseCase<Order, Failure<InvalidQuantity>, Quote>`.

## Go further

- [Browse the tutorial](docs/tutorial/README.md), start with [your first use case](docs/tutorial/01-first-use-case.md) or jump to [typed errors](docs/tutorial/02-typed-errors.md).
- [Choose a design](docs/design-guidance.md) or read [why use cases deserve a name](docs/make-use-cases-explicit.md).
- [Look up an API](docs/reference.md) or [connect a framework](docs/recipes/README.md).
- [Explore the full guide](docs/guide.md) for registration, repositories, error mapping and testing.
- [Check release notes](CHANGELOG.md) or [prepare for 0.13.0](docs/migrations/0.13.0.md).

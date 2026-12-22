# Workflow

Workflow is a small Kotlin library for writing the use cases of an application: place an order, register a user, cancel a subscription. A use case is one function you can read from top to bottom. It tells its caller how it can fail, cleans up after itself, and reports what it did.

## Why

Here is a use case as a service method.

```kotlin
suspend fun placeOrder(command: PlaceOrder): OrderDto {
  val customer = customers.find(command.customerId) ?: throw UnknownCustomerException()
  val price = catalog.price(command.items)
  val total = if (customer.member) price * 9 / 10 else price
  payments.charge(command.orderId, command.cardToken, total) // throws when the card is declined
  val order = OrderDto(command.orderId, total)
  orders.save(order) // if this throws, the customer has paid for nothing
  return order
}
```

It's easy to read. But its signature doesn't say that a card can be declined, a failed save leaves a charge behind, and when it fails in production the log won't say which part failed.

Here it is with Workflow.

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

It's still ordinary Kotlin, and now:

- **The type says how it can fail.** The result is a `UseCase<PlaceOrder, Failure<OrderError>, OrderDto>`. Calling it returns an Arrow `Either`, so the compiler makes the caller deal with a declined card.
- **A failed save refunds the charge.** `undo` runs when a later part fails, crashes or is cancelled.
- **Every run is reported.** You get the outcome, the duration of each step, and the step where it stopped. Exceptions are logged with their stack trace.

You can also run steps in parallel, start work in the background, and publish events once the use case succeeds. Workflow runs inside one process. It doesn't store progress or resume after a restart.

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
  implementation("io.liquidsoftware:workflow:0.14.0")
  runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
}

kotlin { jvmToolchain(17) }
application { mainClass.set("MainKt") }
```

**src/main/kotlin/Main.kt**

```kotlin
import arrow.core.raise.context.ensure
import io.liquidsoftware.workflow.useCase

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

0.14.0 is not on Maven Central yet. For the latest release, see [the 0.12.1 documentation](https://github.com/edreyer/workflow/tree/v0.12.1#readme).

## Learn more

- [Guide](docs/guide.md): everything the library does, in one page.
- [Recipes](docs/recipes/README.md): Ktor, Spring Boot, transactions, metrics, Java callers and input validation.
- [Upgrade to 0.14.0](docs/migrations/0.14.0.md) and [release notes](CHANGELOG.md).

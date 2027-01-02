# UseKase

> **Write each thing your application does as one Kotlin function that you can read from top to bottom.**

UseKase is a small Kotlin library for the use cases of an application: place an order, register a user, cancel a subscription. You write the steps in the order they happen. The library adds typed errors, undo, parallel work and a report of every run.

[The problems it solves](#problems-it-solves) · [Try it](#try-it) · [Guide](docs/guide.md)

## Problems it solves

1. [You can't see what a use case does](#you-cant-see-what-a-use-case-does)
2. [Services know too much about each other](#services-know-too-much-about-each-other)
3. [Callers can't tell what can go wrong](#callers-cant-tell-what-can-go-wrong)
4. [A failure halfway leaves a mess](#a-failure-halfway-leaves-a-mess)
5. [Nobody knows what happened in production](#nobody-knows-what-happened-in-production)
6. [Work at the same time is hard to get right](#work-at-the-same-time-is-hard-to-get-right)
7. [Side effects break the thing that matters](#side-effects-break-the-thing-that-matters)

### You can't see what a use case does

Where does "place an order" live in your code? In many applications, nowhere in particular. Each service holds a piece of many use cases, and no file holds a whole one. The use case is *implicit*: you find out what it does by following calls.

![On the left, the steps of three use cases are scattered over six services, connected by tangled lines. On the right, each use case lists its own steps in order and calls services that don't call each other.](assets/implicit-vs-explicit.svg)

**Often:** it looks like one function, but services call services, which call more services. The comments show what you only learn by opening each of them.

```kotlin
suspend fun placeOrder(command: PlaceOrder): OrderDto {
  // PricingService → CatalogService
  //                → DiscountService → CustomerService (throws when the customer is unknown)
  val total = pricingService.total(command.customerId, command.items)

  // PaymentService → CustomerService (loads the same customer again)
  //                → CardGateway (throws when the card is declined)
  paymentService.charge(command.orderId, command.customerId, command.cardToken, total)

  val order = OrderDto(command.orderId, total)
  orderRepository.save(order)
  return order
}
```

**With UseKase:** the use case is *explicit*. It has a name, and one function says what happens and in which order.

```kotlin
useCase("PlaceOrder") { command: PlaceOrder ->
  val customer = step("load-customer") { customers.find(command.customerId) }
  val price = step("price-items") { catalog.price(command.items) }
  val total = memberPrice(customer, price)
  step("charge-card") {
    withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, total) }
  }
  val order = OrderDto(command.orderId, total)
  step("save-order") { orders.save(order) }
  order
}
```

Now you can see that the customer is loaded once and that members pay a different price. It's still ordinary Kotlin, with no annotations or generated code: use `if`, `for` and `return` as you always do, and wrap the parts that matter in a named `step`. Your list of use cases becomes a table of contents for the application.

### Services know too much about each other

A change in one service breaks another, and testing a single rule takes half of the application.

![On the left, PricingService and PaymentService depend on other services, and both end up at CustomerService. On the right, only the PlaceOrder use case depends on customers, catalog, memberPrice and payments.](assets/service-dependencies.svg)

**Often:** each service does its own job and also coordinates others. Here, testing the member discount takes a `CustomerService`.

```kotlin
class PricingService(private val catalogService: CatalogService, private val discountService: DiscountService) {
  suspend fun total(customerId: String, items: List<Item>): Long =
    discountService.apply(customerId, catalogService.price(items))
}

class DiscountService(private val customerService: CustomerService) {
  suspend fun apply(customerId: String, price: Long): Long =
    if (customerService.find(customerId).member) price * 9 / 10 else price
}
```

**With UseKase:** the use case does the coordinating and hands each function what it needs. The dependencies between services go away, and each function can follow the single responsibility principle. `PricingService` isn't needed at all, and the discount is a plain function:

```kotlin
fun memberPrice(customer: Customer, price: Long): Long =
  if (customer.member) price * 9 / 10 else price
```

Its test needs no services either:

```kotlin
assertEquals(900, memberPrice(alice, 1_000))
```

### Callers can't tell what can go wrong

A method that returns an `OrderDto` seems to always return one.

![On the left, placeOrder shows one result and hides three kinds of exceptions. On the right, its type shows success, each declared error and unexpected exceptions, and each has an HTTP status.](assets/visible-failures.svg)

**Often:** failures are exceptions, and the signature doesn't mention them. The caller handles the ones somebody remembered.

```kotlin
suspend fun post(command: PlaceOrder): Int =
  try {
    orderService.placeOrder(command)
    201
  } catch (e: UnknownCustomerException) {
    404
  } catch (e: CardDeclinedException) {
    402
  } // What else can it throw? Read every service to find out.
```

**With UseKase:** the failures are part of the type, `UseCase<PlaceOrder, Failure<OrderError>, OrderDto>`. Calling it returns an [Arrow](https://arrow-kt.io) `Either`. When you add an error to `OrderError`, this function doesn't compile until you handle it:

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

### A failure halfway leaves a mess

The card is charged, and then the order can't be saved.

**Often:** nobody refunds the customer, or the cleanup is nested by hand and misses a case.

```kotlin
val reservation = stockService.reserve(command.items)
try {
  val chargeId = paymentService.charge(command.orderId, command.customerId, command.cardToken, order.total)
  try {
    orderRepository.save(order)
  } catch (e: Exception) {
    paymentService.refund(chargeId) // if the caller gave up, this is cancelled too, and nobody gets a refund
    throw e
  }
} catch (e: Exception) {
  stockService.release(reservation) // one more level for each step
  throw e
}
```

**With UseKase:** each step says how to undo itself. If the use case later fails, crashes or is cancelled, the finished steps are undone, last one first.

```kotlin
for (item in command.items) {
  step("reserve-stock", undo = { stock.release(it) }) { stock.reserve(item) }
}
step("charge-card", undo = { payments.refund(it) }) {
  withError(OrderError::PaymentFailed) { payments.charge(command.orderId, command.cardToken, order.total) }
}
step("save-order") { orders.save(order) }
```

![Price items, reserve stock and charge card succeed. Save order fails. The card is then refunded, the stock is released, and the caller gets the failure.](assets/undo.svg)

### Nobody knows what happened in production

**Often:** every call that matters gets its own logging and timing, until someone forgets one.

```kotlin
val start = System.nanoTime()
try {
  paymentService.charge(command.orderId, command.customerId, command.cardToken, total)
} catch (e: Exception) {
  log.error("Charging the card failed", e)
  throw e
} finally {
  timers.record("charge-card", System.nanoTime() - start)
} // and the same again around every other call
```

**With UseKase:** the steps already have names, so every run is reported. Exceptions are logged with the step and the stack trace, and one listener gets a summary of each run:

```kotlin
val config = useCaseConfig { onSummary { summary -> metrics.record(summary) } }
```

A summary says how the run ended, how long each step took, and where it stopped. Here is one, drawn as a timeline. The library gives you the data, and you send it to your own metrics or tracing.

![A timeline of one PlaceOrder run of 262 ms. Two steps load data at the same time, charging the card takes 130 ms, and the receipt is sent last.](assets/run-timeline.svg)

### Work at the same time is hard to get right

Starting two calls together is easy. Knowing what each of them did when one fails is not.

![On the left, the customer lookup fails and the price lookup is cancelled halfway. On the right, the price lookup finishes first, and then the finished steps are undone.](assets/parallel-failure.svg)

**Often:** calls wait for each other for no reason, or you start and await them by hand.

```kotlin
val (customer, price) = coroutineScope {
  val customer = async { customerService.find(command.customerId) }
  val price = async { catalogService.price(command.items) }
  customer.await() to price.await() // if one fails, the other is cancelled halfway
}
```

**With UseKase:** `parallel` runs the steps together. If one fails, the others finish first, so that `undo` knows what to clean up.

```kotlin
val (customer, price) = parallel(
  { step("load-customer") { customers.find(command.customerId) } },
  { step("price-items") { catalog.price(command.items) } },
)
```

### Side effects break the thing that matters

A receipt and an event are less important than the order, but they can decide how it ends.

![On the left, an event is published for an order that is never saved, and a failed receipt makes a saved order look failed. On the right, a failed save drops the event, and a failed receipt leaves the order a success.](assets/side-effects.svg)

**Often:** emails and events are ordinary calls, so they can fail an order that is fine, or announce one that isn't.

```kotlin
eventBus.publish(OrderPlaced(order.orderId, order.total)) // if the save fails, this order never existed
orderRepository.save(order)
mailer.sendReceipt(customer.email, order) // if the mail server is down, a saved order looks failed
```

**With UseKase:** events go out only after the use case succeeds. Work started with `launch` can fail without failing the use case, and the summary says so.

```kotlin
emit(OrderPlaced(order.orderId, order.total))
step("save-order") { orders.save(order) }
launch("send-receipt", timeout = 5.seconds) { mailer.sendReceipt(customer.email, order) }
```

### And the rest

- [Retries and time limits](docs/guide.md#limit-retry-and-undo) go around or inside any step.
- [`recover`](docs/guide.md#tell-callers-how-it-can-fail) continues with a fallback after an error you declared. Exceptions still stop the use case, so a bug never turns into a fallback.
- [Exception messages](docs/guide.md#see-what-happened-in-production) can hold user data, so they stay out of the log unless you ask for them.
- [A correlation ID](docs/guide.md#see-what-happened-in-production) follows one request through the logs, also on other threads.
- [Tests](docs/guide.md#test) call the use case with fakes. There is no container to start.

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

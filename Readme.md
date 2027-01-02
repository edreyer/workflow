# UseKase

> **Your application places orders. You should be able to open one function and read how.**

UseKase is a small Kotlin library for the use cases of an application: place an order, register a user, cancel a subscription. You write the steps in the order they happen, in ordinary Kotlin. Typed errors, undo, parallel work and a report of every run come with it.

It's inspired by functional programming, and pragmatic about it. Errors are values, and use cases are functions that you can pass around and call from one another. But you don't need to know what a monad is: you write plain Kotlin from top to bottom, and your repositories and payment clients stay as they are.

[The problems it solves](#problems-it-solves) · [Try it](#try-it) · [Guide](docs/guide.md)

## Problems it solves

1. [Your use cases are everywhere and nowhere](#your-use-cases-are-everywhere-and-nowhere)
2. [Every service knows every other service](#every-service-knows-every-other-service)
3. [Your signatures are lying to you](#your-signatures-are-lying-to-you)
4. [Half an order is worse than none](#half-an-order-is-worse-than-none)
5. [Production is a black box](#production-is-a-black-box)
6. [Parallel code falls apart when something fails](#parallel-code-falls-apart-when-something-fails)
7. [A receipt email can sink an order](#a-receipt-email-can-sink-an-order)

### Your use cases are everywhere and nowhere

Quick: where does "place an order" live in your code? In many applications, the honest answer is "sort of all over". Every service holds a piece, and no file holds the whole thing. The use case is *implicit*, and the only way to read it is to play detective.

![On the left, the steps of three use cases are scattered over six services, connected by tangled lines. On the right, each use case lists its own steps in order and calls services that don't call each other.](assets/implicit-vs-explicit.svg)

**The old way:** it looks like one tidy function. Don't be fooled. Services call services, which call more services, and the comments show what you only find out by opening every one of them.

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

**With UseKase:** the use case is *explicit*. It has a name, and the whole story is on one screen.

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

Members get a better price, and you didn't have to dig for that. The customer is loaded once, not twice. There are no annotations, no generated code and no magic: use `if`, `for` and `return` as you always do, and wrap the parts that matter in a named `step`. New on the team? Your list of use cases is the table of contents.

### Every service knows every other service

You touch one service and break another. You want to test one rule, and end up building half of the application first.

![On the left, PricingService and PaymentService depend on other services, and both end up at CustomerService. On the right, only the PlaceOrder use case depends on customers, catalog, memberPrice and payments.](assets/service-dependencies.svg)

**The old way:** every service has a day job, and also manages its colleagues. That's 10% off for members, and you can't test it without a `CustomerService`.

```kotlin
class PricingService(
  private val catalogService: CatalogService,
  private val discountService: DiscountService,
) {
  suspend fun total(customerId: String, items: List<Item>): Long =
    discountService.apply(customerId, catalogService.price(items))
}

class DiscountService(private val customerService: CustomerService) {
  suspend fun apply(customerId: String, price: Long): Long =
    if (customerService.find(customerId).member) price * 9 / 10 else price
}
```

**With UseKase:** the use case does the coordinating, so services can stop calling each other. Each function gets what it needs and does one thing, which is the single responsibility principle without the lecture. `PricingService` only passed things along, so it's gone. The discount is now this:

```kotlin
fun memberPrice(customer: Customer, price: Long): Long =
  if (customer.member) price * 9 / 10 else price
```

And this is its test. All of it:

```kotlin
assertEquals(900, memberPrice(alice, 1_000))
```

### Your signatures are lying to you

`placeOrder` says it returns an `OrderDto`. It leaves out the part about unknown customers and declined cards.

![On the left, placeOrder shows one result and hides three kinds of exceptions. On the right, its type shows success, each declared error and unexpected exceptions, and each has an HTTP status.](assets/visible-failures.svg)

**The old way:** failures are exceptions that nobody mentions. You catch the ones you remember, and your users discover the rest.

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

**With UseKase:** the type tells the truth: `UseCase<PlaceOrder, Failure<OrderError>, OrderDto>`. Calling it returns an [Arrow](https://arrow-kt.io) `Either`, with the order or the reason there isn't one. Add an error to `OrderError`, and this function won't compile until you handle it. Forgetting is no longer an option:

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

### Half an order is worse than none

You charged the card. Then the database went down. Congratulations, your customer just paid for nothing.

**The old way:** nobody thought of it, or somebody did and wrote this pyramid. It still loses the refund when the caller gives up.

```kotlin
val reservation = stockService.reserve(command.items)
try {
  val chargeId =
    paymentService.charge(command.orderId, command.customerId, command.cardToken, order.total)
  try {
    orderRepository.save(order)
  } catch (e: Exception) {
    paymentService.refund(chargeId) // cancelled too if the caller gave up: no refund
    throw e
  }
} catch (e: Exception) {
  stockService.release(reservation) // one more level for each step
  throw e
}
```

**With UseKase:** each step says how to undo itself, and that's the whole job. If the use case later fails, crashes or is cancelled, the finished steps are undone, last one first. No pyramid.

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

### Production is a black box

**The old way:** ten lines of logging and timing around one line of work. Repeat for every call, and hope nobody forgets the one that breaks at 3 a.m.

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

**With UseKase:** you already named the steps, so you're done. Exceptions are logged with the step and the stack trace, and one line gets you a summary of every run of every use case that has this config:

```kotlin
val config = useCaseConfig { onSummary { summary -> metrics.record(summary) } }
```

How did it end? Where did it stop? Which step is slow? It's all in there. Here is one run, drawn as a timeline. The library gives you the data, and you send it to the metrics or tracing you already have.

![A timeline of one PlaceOrder run of 262 ms. Two steps load data at the same time, charging the card takes 130 ms, and the receipt is sent last.](assets/run-timeline.svg)

### Parallel code falls apart when something fails

Starting two calls together is the easy part. Then one of them fails, and what did the other one do?

![On the left, the customer lookup fails and the price lookup is cancelled halfway. On the right, the price lookup finishes first, and then the finished steps are undone.](assets/parallel-failure.svg)

**The old way:** you run things one by one and make your users wait, or you juggle `async` and `await` by hand.

```kotlin
val (customer, price) = coroutineScope {
  val customer = async { customerService.find(command.customerId) }
  val price = async { catalogService.price(command.items) }
  customer.await() to price.await() // if one fails, the other is cancelled halfway
}
```

**With UseKase:** say what runs together, and you're done. If one step fails, the others finish first, and then the ones that succeeded can be undone. Rather stop everything at once? That's one parameter.

```kotlin
val (customer, price) = parallel(
  { step("load-customer") { customers.find(command.customerId) } },
  { step("price-items") { catalog.price(command.items) } },
)
```

### A receipt email can sink an order

The order is saved and the card is charged. Then the mail server hiccups, and your customer sees an error page. Really?

![On the left, an event is published for an order that is never saved, and a failed receipt makes a saved order look failed. On the right, a failed save drops the event, and a failed receipt leaves the order a success.](assets/side-effects.svg)

**The old way:** nice-to-haves get the same power as the thing that matters. They can fail an order that is fine, or announce one that doesn't exist.

```kotlin
eventBus.publish(OrderPlaced(order.orderId, order.total)) // if the save fails, this order never existed
orderRepository.save(order)
mailer.sendReceipt(customer.email, order) // if the mail server is down, a saved order looks failed
```

**With UseKase:** the order is in charge. Your event listener hears about an event only if the use case succeeds. A receipt that you `launch` can fail all it wants: the order stands, and the summary tells you about the receipt. The caller does wait for it, which is why it has a timeout.

```kotlin
emit(OrderPlaced(order.orderId, order.total))
step("save-order") { orders.save(order) }
launch("send-receipt", timeout = 5.seconds) { mailer.sendReceipt(customer.email, order) }
```

### And there's more

- [Retries and time limits](docs/guide.md#limit-retry-and-undo) go around or inside any step.
- [`recover`](docs/guide.md#tell-callers-how-it-can-fail) continues with a fallback after an error you declared. Exceptions still stop the use case, so a bug never turns into a fallback.
- [Exception messages](docs/guide.md#see-what-happened-in-production) can hold user data, so they stay out of the log unless you ask for them.
- [A correlation ID](docs/guide.md#see-what-happened-in-production) follows one request through the logs, also on other threads.
- [Tests](docs/guide.md#test) call the use case with fakes. There is no container to start.

UseKase fits into [Ktor](docs/recipes/ktor.md), [Spring Boot](docs/recipes/spring.md) and [Java](docs/recipes/java.md) applications, and you can adopt it one use case at a time. And what it doesn't do: UseKase runs inside one process. If that process dies, nothing is undone, and nothing resumes after a restart. If you need that, use a workflow engine.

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

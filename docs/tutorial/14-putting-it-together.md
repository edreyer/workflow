# 14. Putting It Together

Code: [`Ch14PuttingItTogether.kt`](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/Ch14PuttingItTogether.kt)

This chapter assembles the whole order use case from the earlier chapters, wires it into an application, and tests it and its callers. Open the code file for the complete program; this page walks through its shape.

## The Use Case

```kotlin
fun placeOrder(services: Services, config: UseCaseConfig): UseCase<PlaceOrder, ApiError, OrderDto> =
  useCase("PlaceOrder", errors = ::toApiError, config = config) {
    startWith { command ->
      ensure(command.items.isNotEmpty()) { OrderError.EmptyCart }
      ensure(command.items.all { it.quantity > 0 }) { OrderError.InvalidQuantity }
      Cart(command.orderId, command.customerId, command.items, command.cardToken, command.express)
    }
      .parallelJoin(loadCustomer(services.customers), priceItems(services.catalog)) { customer, total ->
        PricedOrder(this, customer, total)
      }
      .thenIf(memberDiscount) { order -> order.customer.member }
      .then(chargeCard(services.gateway))
      .then(fulfil(services.mailer))
      .result { shipment -> OrderDto(shipment.paid.order.cart.orderId, shipment.paid.order.total, shipment.trackingNumber) }
      .logging {
        success { (shipment) -> field("express", shipment.paid.order.cart.express) }
      }
  }
```

It reads as the business process: validate the cart, load the customer and price the items at once, apply the member discount, charge the card, fulfil. Every line names a step, and the details live elsewhere:

- `loadCustomer` and `priceItems` are reusable steps over plain domain services that raise `OrderError` (chapters 3 and 4).
- `chargeCard` adds a timeout and retries to a `PaymentError` step, emits `OrderPaid`, and adapts its errors with `mapError` (chapters 4, 5 and 10):

  ```kotlin
  fun chargeCard(gateway: PaymentGateway): Workflow<PricedOrder, PaidOrder, OrderError> =
    workflow<PricedOrder, PaidOrder, PaymentError>("charge-card") { order ->
      val key = PaymentKey(order.customer.id, order.cart.orderId)
      val chargeId = gateway.charge(key, order.cart.cardToken, order.total)
      emit(OrderPaid(order.customer.id, chargeId))
      PaidOrder(order, chargeId)
    }
      .timeout(2.seconds) { PaymentError.TimedOut }
      .retry(transient)
      .mapError { OrderError.PaymentFailed(it) }
  ```

- `fulfil` is a reusable pipeline that branches on shipping speed and launches the receipt email, adapting the mail step to the shipment with `mapInput` (chapters 6, 7, 9 and 11):

  ```kotlin
  fun fulfil(mailer: Mailer): Pipeline<PaidOrder, OrderError, Shipment> =
    pipeline<PaidOrder, OrderError>()
      .branch(ifTrue = expressShipping, ifFalse = standardShipping) { paid -> paid.order.cart.express }
      .thenLaunch(sendReceipt(mailer).mapInput { shipment: Shipment -> shipment.paid.order.customer }, timeout = 5.seconds)
  ```

- `toApiError` maps every failure, including each `PaymentError`, to an HTTP-style error with nested exhaustive `when`s (chapter 2).

## Retrying With A Payment Key

Unlike [chapter 10](10-resilience.md), this provider deduplicates payments. We assume one payment per customer and order. The caller keeps the same order ID across retries and replays. The request ID can change for tracing. Using it as the payment key would make each replay look like a new payment. Using the amount alone would collapse distinct payments. For multiple payments on an order, give each logical payment its own stable ID.

The schedule retries only `Unavailable` and `TimedOut`. In the lost-reply test, the gateway records the first debit and never answers. The second request uses the same key and returns the original charge ID. The test checks **two requests, one debit and one recorded step**. Reusing the key with a different token or amount raises `KeyConflict` (HTTP 409).

The fake covers sequential calls in one process. With a real provider, verify atomic deduplication, payload checks and key lifetime. Reconcile unresolved payments before the key expires. Replaying the whole use case can still repeat fulfilment or email. Each external effect needs its own protection.

## Wiring It Into An Application

The use case is built by a function of its dependencies. With plain constructors, call it at startup. When a dependency injection container wants one type per use case, delegate to the built use case:

```kotlin
class PlaceOrderUseCase(services: Services, config: UseCaseConfig) :
  UseCase<PlaceOrder, ApiError, OrderDto> by placeOrder(services, config)
```

Callers depend on the `UseCase` type, not on how it is built, and pass request metadata as context:

```kotlin
class OrderController(private val placeOrder: UseCase<PlaceOrder, ApiError, OrderDto>) {
  suspend fun post(command: PlaceOrder, requestId: String): Pair<Int, Any> =
    placeOrder(command, WorkflowContext.of(WorkflowContext.CORRELATION_ID to requestId)).fold(
      ifLeft = { error -> error.status to error.code },
      ifRight = { dto -> 201 to dto },
    )
}
```

## Testing

Test at three levels, each with plain functions:

1. **Domain functions** with `either { }`, without the library (chapter 3).
2. **Steps** by calling them: `priceItems(catalog)(cart)` returns the state and events, or the `Failure` (chapter 4).
3. **Use cases** with fake services, asserting on the mapped result. Register an `onSummary` listener to check which steps ran:

   ```kotlin
   val result = PlaceOrderUseCase(services, config)(PlaceOrder("o-1", "alice", listOf(LineItem("book", 2)), "tok", express = true))
   // Either.Right(OrderDto("o-1", 2_700, "EXP-ch-1")), after one retried charge
   ```

And callers of a use case don't need its services at all. `UseCase` is a `fun interface`, so a test stands in a lambda:

```kotlin
val controller = OrderController(UseCase { _, _ -> Either.Left(ApiError(503, "payment-unavailable")) })
controller.post(command, "req-1") // 503 to "payment-unavailable"
```

### Trace a rejection from input to caller

Try a cart with two pens on the first line and zero on the second. A positive total would hide the bad line. Follow `InvalidQuantity` in the [complete example](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/Ch14PuttingItTogether.kt) through three places.

1. `OrderError` declares `data object InvalidQuantity : OrderError`.
2. `startWith` checks every line before the first lookup. The separate empty-cart check matters because `all` is true for an empty list.
3. `toApiError` maps `OrderError.InvalidQuantity` to `ApiError(400, "invalid-quantity")`. Remove that branch and Kotlin flags the incomplete `when`.

The tests cover both zero and negative quantities. Each checks that the caller gets the typed error, the gateway receives no request and the mailer sends nothing.

## Where To Go Next

- [Recipes](../recipes/README.md) show the use case behind Ktor and Spring Boot, with metrics, transactions and Java callers.
- [Workflow Reference](../reference.md) covers every method and its edge cases.
- [Design Guidance](../design-guidance.md) covers when to use the library, how to size steps, and what to test.
- [Make the Use Cases of Your App Explicit](../make-use-cases-explicit.md) explains the problem the library solves.

# Design Guidance

This library is useful when a business operation is more than a single service call. It gives that operation a visible, typed shape:

```text
input -> initial state -> workflow steps -> final state/events -> output
```

## When To Use It

Use `workflow` when a use case has one or more of these properties:

- multiple domain steps that must run in a specific order
- conditional work based on prior results
- independent work that can run in parallel
- emitted domain events
- application-boundary input/output mapping
- a need for typed, explicit failure behavior
- a need to see the whole use case in one place

Do not reach for it when a plain function or one service method is clearer. The point is to reduce orchestration complexity, not to wrap every operation in ceremony.

## Workflows Versus Services

Services and workflows can coexist, but they should carry different responsibilities.

Services provide capabilities:

- persist a user
- send an email
- publish a message
- call an external API
- calculate a price

Workflows represent steps in a business flow:

- validate a registration
- reserve inventory
- process a payment
- prepare a shipment
- notify a customer

A workflow may call services to do the technical work. A workflow should not call other workflows directly. Compose workflows in the use case pipeline instead.

A use case is not a step either. Each use case has its own logging, summary, and error mapping, so nesting one inside another would report the inner request twice and map its errors to an output type the outer pipeline then has to undo. When a flow such as "register, then onboard" belongs to one request, make it one use case whose steps cover both. To share a sequence of steps between use cases, build it once with `pipeline<S, E>()` and append it with `then`. When it spans requests or needs compensation (a saga), coordinate the use cases in your application layer, where each one stays a separate, observable unit.

## Designing Workflow State

Prefer explicit state types for meaningful transitions:

```kotlin
data class OrderDraft(...)
data class ValidatedOrder(...)
data class PricedOrder(...)
class InStockOrder(val priced: PricedOrder)
class PaidOrder(...)
```

Any type can be workflow state; no marker interface is needed. This makes the flow easier to read and gives the compiler more useful boundaries: each pipeline call returns a pipeline typed by the last step's output, so the compiler checks that each step accepts the previous step's output. Avoid using one large mutable state object that every step edits in place.

Good workflow state is:

- specific to the stage of the use case
- immutable
- free of framework types
- named in domain language
- large enough to describe the transition, but not a dumping ground

### Model prerequisites as types

Suppose a shop requires stock confirmation before it charges a card. If checking inventory returns another `PricedOrder` with a Boolean flag, the pipeline still compiles when someone removes the check. Give the successful check a distinct output and make payment require it.

```kotlin
private val checkInventory = workflow<PricedOrder, InStockOrder, OrderError>("check-inventory") { priced ->
  ensure(inventory.isAvailable(priced)) { OrderError.OutOfStock }
  InStockOrder(priced)
}

private val capturePayment = workflow<InStockOrder, PaidOrder, OrderError>("capture-payment") { confirmed ->
  val paid = payments.capture(confirmed)
  emit(PaymentCaptured(paid.orderId, paid.total))
  paid
}
```

Try removing `.then(checkInventory)` in [OrderProcessingExampleTest](../src/test/kotlin/io/liquidsoftware/workflow/OrderProcessingExampleTest.kt). The next step requires an `InStockOrder`, but the pipeline still holds a `PricedOrder`. Restore the check and try an unavailable item. The use case returns a typed rejection before calling the payment service. Shipping likewise requires a `PaidOrder`.

Use `guard` when a check can stop the flow and later steps need only the original state. Introduce a new type when a later step should be impossible to wire in without the check.

Kotlin checks the types you connect. Restrict who can construct a confirmed order if its origin matters. Checking availability alone does not reserve stock. The same confirmed order can also be passed to payment twice. For retries, use a stable key that the payment provider deduplicates for that operation.

## Designing Workflow Steps

Keep workflow steps focused. A good step has one reason to change and a clear state transition:

```text
RegistrationDraft -> ValidRegistration
ValidRegistration -> RegisteredUser
OrderDraft -> PricedOrder
```

If a workflow name contains "and", it may be doing too much. Split it unless the two actions are truly one domain operation.

## Application Boundaries

Use `useCase` at application/module boundaries. It keeps boundary concerns in one place:

- public input type
- initial state mapping
- workflow composition
- error mapping
- public output projection

```kotlin
val registerUser: UseCase<RegisterUserCommand, ApplicationError, UserDto> =
  useCase(name = "RegisterUser", errors = ::toApplicationError) {
    startWith { command -> command.toInitialState() }
      .then(validateRegistration)
      .then(createUser(users))
      .result { user -> user.toDto() }
  }
```

The `result { }` block can also read the pipeline's `events` and `context` when the output needs more than the final state.

## Parallel Work

Use `parallelJoin` for independent state-producing workflows:

```kotlin
.parallelJoin(calculateSubtotal, calculateTax) { subtotal, tax ->
  PricedOrder(
    orderId = orderId, // `this` is the current state
    subtotal = subtotal.amount,
    tax = tax.amount,
  )
}
```

Use `parallel(...)` when the workflows are side effects and the current state should continue unchanged:

```kotlin
.parallel(sendReceiptEmail, publishPaymentEvent)
```

Both parallel policies require independent effects. `FailFast` can cancel a wait after a remote system has accepted the request. When an effect depends on a decision, sequence it after that decision.

Use `thenLaunch` for optional effects once their prerequisites have succeeded. [Save before sending a confirmation](tutorial/09-launched-work.md). Use `awaitLaunched()` to wait earlier in the chain. The use case waits for outstanding work before `result`, even if you omit `awaitLaunched()`.

## Events

Carry required data in the state and use events to announce facts. Suppose shipping requires a payment receipt. If the gateway can omit the receipt ID, handle that outcome in the payment step.

```kotlin
.then("pay") { order ->
  val response = gateway.charge(order)
  val id = ensureNotNull(response.receiptId) { OrderError.NeedsReconciliation }
  PaidOrder(order, id)
}
.then(prepareShipment) // accepts PaidOrder
```

A missing ID now stops the pipeline before shipment. Checking for a payment event only in `result` would discover the problem after shipping. A missing receipt can leave the charge outcome unknown, so reconcile it before attempting another charge.

Use `events.lastEvent<T>()` for optional facts. Reserve `requireEvent<T>()` for an event the pipeline guarantees. If the event is missing, Workflow reports a composition error as `Failure.Unexpected`. For example, a registration use case can return the event itself.

```kotlin
.result { requireEvent<UserRegisteredEvent>() }
```

Otherwise, prefer projecting from the final state:

```kotlin
.result { user -> user.toDto() }
```

## Error Boundaries

Model expected business failures as your own sealed error types, and raise them from steps. They need no library supertype:

```kotlin
sealed interface RegistrationError {
  data object EmailTaken : RegistrationError
  data class WeakPassword(val reason: String) : RegistrationError
}
```

At the application boundary, map each `Failure` to the error type your caller expects. Because the hierarchy is sealed, the `when` needs no `else`:

```kotlin
fun toApplicationError(failure: Failure<RegistrationError>): ApplicationError = when (failure) {
  is Failure.Raised -> when (val error = failure.error) {
    RegistrationError.EmailTaken -> ApplicationError.Conflict
    is RegistrationError.WeakPassword -> ApplicationError.Invalid(error.reason)
  }
  is Failure.Unexpected -> ApplicationError.Internal
}

useCase(name = "RegisterUser", errors = ::toApplicationError) {
  // ...
}
```

The mapper should be total and non-throwing. If callers can work with the `Failure` itself, omit `errors`.

## Testing

Test at two levels:

- Workflow tests should verify one state transition and its emitted events/context. Call the step directly, as in `validateOrder(draft)`, to get its `WorkflowResult`.
- Use case tests should verify composition, branching, projection, and boundary error mapping.

Useful edge cases:

- invalid `startWith` input
- workflow failure short-circuiting
- conditional branch skipped
- conditional branch executed
- missing projected event
- projection mapper throws
- error mapper behavior
- context passed through the boundary

## Naming

Use stable operational names:

```kotlin
useCase(name = "RegisterUser") { ... }
```

Names are used in debug logs and summaries. Do not include user data, request data, IDs, emails, filenames, or other sensitive values.

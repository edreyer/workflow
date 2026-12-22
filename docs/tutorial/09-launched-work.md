# 9. Background Work

Code: [`Ch09LaunchedWork.kt`](../../src/test/kotlin/io/liquidsoftware/workflow/tutorial/Ch09LaunchedWork.kt)

A confirmation tells the customer the order was saved. If you launch the email before saving, a rejected save can still send that message. Save first. Then send the email while looking up an independent delivery estimate. A mail outage should leave the saved order intact.

## `thenLaunch` And `awaitLaunched`

```kotlin
fun sendConfirmation(mailer: Mailer): Workflow<Order, Unit, OrderError> =
  workflow("send-confirmation") { order ->
    mailer.send(order.email)
    emit(ConfirmationEmailed(order.id))
  }

fun placeOrder(
  mailer: Mailer,
  config: UseCaseConfig = UseCaseConfig.Default,
  orders: Orders = Orders(),
): UseCase<Order, Failure<OrderError>, OrderConfirmation> =
  useCase("PlaceOrder", config = config) {
    startWith { order -> order }
      .then("save-order") { order -> orders.save(order) }
      .thenLaunch(sendConfirmation(mailer), timeout = 2.seconds)
      .then("estimate-delivery") { order ->
        delay(200)
        DeliveryEstimate(order.id, days = 3)
      }
      .result { estimate ->
        OrderConfirmation(estimate.orderId, estimate.days, emailed = events.any { it is ConfirmationEmailed })
      }
  }
```

The fake save takes 200 ms. If it raises `SaveRejected`, the use case returns at 200 ms without contacting the mailer. On success, `thenLaunch` keeps the current order and the 200 ms estimate overlaps the one-second send. The test clock reads 1.2 seconds at return. Doing all three in sequence would take 1.4 seconds.

`result` automatically waits for pending launches and sees their events. Insert `.awaitLaunched()` earlier if the next step must wait for that work to finish. A later failure also waits for pending launches, so put every prerequisite before the launch.

## What Launched Work Can't Do

Launched work is for side effects that the outcome doesn't depend on:

- A raised error or exception in the launched step leaves the main outcome intact. Each failure becomes a `LaunchedFailureEvent` with the step's id and a message free of user data, and appears in `UseCaseSummary.launchedFailures` (chapter 13).
- Its output is ignored. The pipeline keeps the state it had before `thenLaunch`.
- The use case still waits for it before returning, even when a later step fails. Launched work runs inside the invocation; it is not fire-and-forget beyond it. Cancelling the caller cancels it too.

On 0.12.1, a launched step that cancels its own job can still cancel the call. [The fix in 0.14.0](../migrations/0.14.0.md#cancellation-inside-launched-work) preserves the main outcome in that case too. Caller cancellation still propagates.

```kotlin
placeOrder(Mailer(down = true), config)(order)
// Either.Right(OrderConfirmation("o-1", 3, emailed = false))
// summary.launchedFailures == ["thenLaunch failure send-confirmation (MailUnavailable)"]
```

## Set A Timeout

Because the use case waits for launched work, a hung mail server would hang the order. Pass a `timeout`. A timed-out launch is reported as a launched failure:

```kotlin
.thenLaunch(sendConfirmation(Mailer(latencySeconds = 5)), timeout = 2.seconds)
// events == [LaunchedFailureEvent("send-confirmation", "thenLaunch timeout: send-confirmation")]
```

To set a default for every `thenLaunch` that passes no `timeout`, set `launchTimeout` in the config:

```kotlin
val config = useCaseConfig { launchTimeout(1.seconds) }
```

Timeouts request cancellation. Blocking calls or cleanup can keep the caller waiting past the deadline. Set client timeouts too. Even a timed-out send might have reached the mail server, so `emailed = false` means the step did not confirm delivery.

For reliable delivery after a crash, write an [outbox entry](../recipes/domain-events.md#write-an-outbox-in-the-same-transaction) in the same transaction as the order. A relay can deliver it later.

## What You Learned

- `thenLaunch(step, timeout)` starts side-effect work that later steps don't wait for.
- `awaitLaunched()` merges launched events when something later needs them.
- Workflow reports launched errors and launch timeouts in the summary. The use case waits for launched work, so set a timeout and use clients that cooperate with cancellation.

Next: [Timeouts, retries and fallbacks](10-resilience.md).

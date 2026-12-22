# Transactions

> Not compiled. Written for Spring Framework 6 and 7 and Exposed 1.

Put a database transaction inside the one step that writes, not around the use case.

A transaction around the use case holds a connection while you wait for the payment provider. It also misses work: JDBC transactions belong to a thread, and a coroutine can move to another one. And it can't take back a payment or an email. Use [`undo`](../guide.md#limit-retry-and-undo) for those.

## Spring with JDBC

```kotlin
step("save-order") {
  withContext(Dispatchers.IO) {
    transactions.executeWithoutResult { // a TransactionTemplate
      orders.save(order)
      outbox.append(OrderPlaced(order.id, order.total))
    }
  }
}
```

`withContext(Dispatchers.IO)` keeps the block on one thread, and off the threads that other coroutines need.

## Spring with R2DBC

```kotlin
step("save-order") {
  transactions.executeAndAwait { // a TransactionalOperator
    orders.save(order)
    outbox.append(OrderPlaced(order.id, order.total))
  }
}
```

## Exposed

```kotlin
step("save-order") {
  withContext(Dispatchers.IO) {
    suspendTransaction {
      Orders.insert { it[id] = order.id; it[total] = order.total }
      Outbox.insert { it[type] = "OrderPlaced"; it[orderId] = order.id }
    }
  }
}
```

`suspendTransaction` is in `org.jetbrains.exposed.v1.jdbc.transactions`. For R2DBC, use the one in `org.jetbrains.exposed.v1.r2dbc.transactions` without `withContext`.

## Tell other systems

[`onEvents`](../guide.md#publish-events) delivers events after the use case succeeds. If the process dies in between, they are lost. When another system must hear about every order, use an outbox, as above: save the message in the same transaction as the order, and let a separate job send saved messages. The job can send a message twice, so give each one an ID that receivers can recognize.

## Errors inside a transaction

`raise` inside the transaction rolls it back, because Arrow raises by throwing. The use case then fails with your error as usual.

Don't retry a step that commits and can fail afterwards. The second attempt would save everything again.

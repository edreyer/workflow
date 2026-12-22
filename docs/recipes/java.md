# Java and blocking callers

A use case is a `suspend` function that returns an Arrow `Either`. Code that can't suspend, such as a message listener, a scheduled job or a Java class, needs a small bridge.

## Blocking Kotlin code

```kotlin
fun placeOrderBlocking(command: PlaceOrder, requestId: String): Either<ApiError, OrderDto> =
  runBlocking { placeOrder(command, UseCaseContext.of(UseCaseContext.CORRELATION_ID to requestId)) }
```

The thread waits until the use case is done. Call this only from threads that may block, such as a servlet worker or a Kafka listener, and never from a coroutine.

## Java

Give Java code a Kotlin class that returns a `CompletableFuture` and turns errors into an exception.

```kotlin
class ApiException(val error: ApiError) : RuntimeException(error.code)

/** A Java-friendly face for the use case: a CompletableFuture that fails with ApiException. */
class OrderApi(private val useCase: UseCase<PlaceOrder, ApiError, OrderDto>) : AutoCloseable {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  fun placeOrder(command: PlaceOrder): CompletableFuture<OrderDto> =
    scope.future { useCase(command).getOrElse { throw ApiException(it) } }

  override fun close() = scope.cancel()
}
```

```java
OrderDto order = orderApi.placeOrder(command).join();
```

Cancelling the future cancels the use case. Closing the class cancels all calls that are still running, so close it when your application stops.

The code is tested in [JavaRecipeTest](../../src/test/kotlin/io/liquidsoftware/workflow/docs/JavaRecipeTest.kt).

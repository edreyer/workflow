# Ktor

> Not compiled. Written for Ktor 3 with the `ContentNegotiation` and `CallId` plugins.

A Ktor handler is a coroutine, so a route can call a use case directly. Build the use cases once and pass them to the routes.

```kotlin
fun Application.orderRoutes(placeOrder: UseCase<PlaceOrder, ApiError, OrderDto>) {
  install(ContentNegotiation) { json() }
  install(CallId) {
    retrieveFromHeader(HttpHeaders.XRequestId)
    generate { UUID.randomUUID().toString() }
    replyToHeader(HttpHeaders.XRequestId)
  }

  routing {
    post("/orders") {
      val command = call.receive<PlaceOrderRequest>().toCommand()
      val context = UseCaseContext.of(UseCaseContext.CORRELATION_ID to call.callId.orEmpty())
      placeOrder(command, context).fold(
        ifLeft = { error -> call.respond(HttpStatusCode.fromValue(error.status), ErrorBody(error.code)) },
        ifRight = { order -> call.respond(HttpStatusCode.Created, order) },
      )
    }
  }
}

@Serializable
data class ErrorBody(val code: String)
```

`ApiError` is what the use case's [`errors` function](../guide.md#tell-callers-how-it-can-fail) returns. It holds the HTTP status, so the route needs no `when` of its own. `PlaceOrderRequest` is a `@Serializable` class of plain strings and numbers, and `toCommand()` maps it to the use case's input.

Things to know:

- **Disconnected clients.** By default, Ktor finishes the request after a client disconnects. Install `HttpRequestLifecycle` with `cancelCallOnClose = true` to cancel it. The use case is then cancelled too, and its [undos](../guide.md#limit-retry-and-undo) run.
- **Blocking code.** Wrap JDBC and other blocking calls in `withContext(Dispatchers.IO) { }`, inside the step.
- **Request logs.** With `CallLogging { callIdMdc("correlationId") }`, Ktor's log lines have the same ID as the use case's.
- **Testing.** Pass a lambda as the use case: `orderRoutes(UseCase { _, _ -> Either.Left(ApiError(409, "out-of-stock")) })`.

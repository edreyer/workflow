# Spring Boot

> Not compiled. Written for Spring Boot 3 and 4. Spring MVC needs `kotlinx-coroutines-reactor` on the classpath to call `suspend` methods.

A use case is a value, so it can be a bean like any other.

```kotlin
@Configuration
class UseCases {
  @Bean
  fun useCaseConfig(registry: MeterRegistry, publisher: ApplicationEventPublisher): UseCaseConfig = useCaseConfig {
    onSummary(UseCaseMetrics(registry)::record)
    onEvents { events -> events.forEach(publisher::publishEvent) }
  }

  @Bean
  fun placeOrderUseCase(orders: Orders, payments: Payments, config: UseCaseConfig): UseCase<PlaceOrder, ApiError, OrderDto> =
    placeOrder(orders, payments, config)
}
```

`UseCaseMetrics` is in the [metrics recipe](micrometer.md). Spring looks at the type arguments when it injects, so a constructor parameter of type `UseCase<PlaceOrder, ApiError, OrderDto>` gets this bean.

```kotlin
@RestController
class OrderController(private val placeOrder: UseCase<PlaceOrder, ApiError, OrderDto>) {
  @PostMapping("/orders")
  suspend fun post(
    @RequestBody request: PlaceOrderRequest,
    @RequestHeader("X-Request-Id") requestId: String,
  ): ResponseEntity<Any> =
    placeOrder(request.toCommand(), UseCaseContext.of(UseCaseContext.CORRELATION_ID to requestId)).fold(
      ifLeft = { error -> ResponseEntity.of(ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(error.status), error.code)).build() },
      ifRight = { order -> ResponseEntity.status(HttpStatus.CREATED).body(order) },
    )
}
```

`ApiError` is what the use case's [`errors` function](../guide.md#tell-callers-how-it-can-fail) returns. Keep a `@ControllerAdvice` for what a use case can't see, such as a request body that doesn't parse.

Things to know:

- **Transactions.** `@Transactional` on a `suspend` function doesn't work with JDBC. Put [the transaction in one step](transactions.md).
- **Blocking code.** Wrap JDBC and other blocking calls in `withContext(Dispatchers.IO) { }`, inside the step.
- **Testing.** In a `@WebMvcTest`, provide a bean with a lambda: `UseCase<PlaceOrder, ApiError, OrderDto> { _, _ -> Either.Left(ApiError(409, "out-of-stock")) }`.

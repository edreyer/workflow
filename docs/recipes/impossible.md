# Input validation

> Not compiled. Written for [impossible](https://github.com/edreyer/impossible) 0.1.0 (`io.liquidsoftware:impossible`), a library of Kotlin domain types that can't hold invalid values.

Turn raw input into valid domain types in the first lines of a use case. Everything after that can rely on them. impossible uses the same Arrow `Raise` as Workflow, so the two fit together.

## Stop at the first invalid value

```kotlin
sealed interface OrderError {
  data class InvalidEmail(val error: Email.Error) : OrderError
  data class InvalidQuantity(val error: PositiveInt.Error) : OrderError
}

val placeOrder = useCase("PlaceOrder") { command: PlaceOrder ->
  val email = withError(OrderError::InvalidEmail) { Email.from(command.email) }
  val quantity = withError(OrderError::InvalidQuantity) { PositiveInt.from(command.quantity) }
  step("save-order") { orders.save(email, quantity) }
}
```

## Report every invalid field

For a form or an API request, collect all problems. `validate` does that, and `toProblemDetails()` turns them into an RFC 9457 response body with a pointer, a code and a message for each field.

```kotlin
data class Signup(val email: Email, val name: NonBlankString, val seats: PositiveInt) {
  companion object : ValueFactory<SignupRequest, NonEmptyList<FieldError<ValidationError>>, Signup> {
    context(raise: Raise<NonEmptyList<FieldError<ValidationError>>>)
    override fun from(value: SignupRequest): Signup = validate {
      val email by Email.fieldAt(value.email)
      val name by NonBlankString.fieldAt(value.name)
      val seats by PositiveInt.fieldAt(value.seats)
      Signup(email, name, seats)
    }
  }
}

sealed interface SignupError {
  data class Invalid(val problems: ProblemDetails) : SignupError
  data object EmailTaken : SignupError
}

val signup = useCase("Signup", errors = ::toApiError) { request: SignupRequest ->
  val signup = withError({ failures: NonEmptyList<FieldError<ValidationError>> -> SignupError.Invalid(failures.toProblemDetails()) }) {
    Signup.from(request)
  }
  step("create-account") { accounts.create(signup) } // raises EmailTaken
}
```

Checks that need only the input, such as whether an email address is well formed, belong in the domain types. Checks that need data, such as whether the address is taken, belong in steps.

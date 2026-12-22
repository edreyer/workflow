package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.context.ensure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

class EventsTest {
  private data class OrderPlaced(val id: Int) : Event
  private data object Rejected

  private val received = mutableListOf<List<Event>>()

  private fun placeOrder(config: UseCaseConfig) = useCase("PlaceOrder", config = config) { id: Int ->
    emit(OrderPlaced(id))
    step("save-order") { emit(OrderPlaced(id + 1)) }
    ensure(id > 0) { Rejected }
  }

  @Test
  fun `events are delivered together, in order, after success only`() = runTest {
    val run = placeOrder(useCaseConfig { onEvents { received += it } })

    assertEquals(Either.Left(Failure.Raised(Rejected)), run(0))
    assertEquals(emptyList(), received)
    assertEquals(Either.Right(Unit), run(1))
    assertEquals(listOf(listOf<Event>(OrderPlaced(1), OrderPlaced(2))), received)
  }

  @Test
  fun `a use case without events delivers nothing`() = runTest {
    val run = useCase<_, Nothing, _>("Quiet", config = useCaseConfig { onEvents { received += it } }) { _: Unit -> }

    assertEquals(Either.Right(Unit), run(Unit))
    assertEquals(emptyList(), received)
  }

  @Test
  fun `a listener that throws changes neither the result nor the other listeners`() = runTest {
    val run = placeOrder(useCaseConfig { onEvents { error("bus is down") }; onEvents { received += it } })

    assertEquals(Either.Right(Unit), run(1))
    assertEquals(1, received.size)
  }

  @Test
  fun `delivery finishes although the caller gave up, because the work is done`() = runTest {
    val run = placeOrder(useCaseConfig { onEvents { delay(2.seconds); received += it } })

    assertEquals(null, withTimeoutOrNull(1.seconds) { run(1) })
    assertEquals(1, received.size)
  }
}

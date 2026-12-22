package io.liquidsoftware.workflow

import arrow.core.Either
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
  fun `an undoOnFailure block that fails takes its events with it`() = runTest {
    val summaries = mutableListOf<UseCaseSummary>()
    val config = useCaseConfig { onEvents { received += it }; onSummary { summaries += it } }
    val run = useCase<_, Rejected, _>("PlaceOrder", config = config) { _: Unit ->
      emit(OrderPlaced(1))
      val _ = parallel(
        {
          recover({
            undoOnFailure {
              step("reserve", undo = { emit(OrderPlaced(4)) }) { emit(OrderPlaced(2)) }
              undoOnFailure { withContext(Dispatchers.Default) { emit(OrderPlaced(3)) } }
              delay(20)
              raise(Rejected)
            }
          }) { _: Rejected -> undoOnFailure { emit(OrderPlaced(5)) } }
        },
        { delay(10); emit(OrderPlaced(10)) },
      )
    }

    assertEquals(Either.Right(Unit), run(Unit))
    assertEquals(listOf(listOf<Event>(OrderPlaced(1), OrderPlaced(10), OrderPlaced(4), OrderPlaced(5))), received)
    assertEquals(4, summaries.single().eventsCount)
  }

  @Test
  fun `events of an undo are delivered, also when a block around it fails later`() = runTest {
    val run = useCase<_, Rejected, _>("PlaceOrder", config = useCaseConfig { onEvents { received += it } }) { _: Unit ->
      recover({
        undoOnFailure {
          recover({
            undoOnFailure {
              step("reserve", undo = { emit(OrderPlaced(1)) }) { }
              raise(Rejected)
            }
          }) { _: Rejected -> emit(OrderPlaced(2)) }
          raise(Rejected)
        }
      }) { _: Rejected -> }
    }

    assertEquals(Either.Right(Unit), run(Unit))
    assertEquals(listOf(listOf<Event>(OrderPlaced(1))), received)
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

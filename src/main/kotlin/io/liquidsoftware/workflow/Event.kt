@file:MustUseReturnValues

package io.liquidsoftware.workflow

import java.time.Instant
import java.util.UUID

/**
 * Marks a domain fact that a use case records with [UseCaseScope.emit]. It requires no members, so events carry
 * only the fields your domain needs.
 */
public interface Event

/**
 * Optional base type for events that want a generated [id] and [timestamp]. Pass your own values to use an
 * injected clock or ID generator.
 */
public abstract class BaseEvent(
  public val id: UUID = UUID.randomUUID(),
  public val timestamp: Instant = Instant.now(),
) : Event

@file:MustUseReturnValues

package io.liquidsoftware.workflow

import org.slf4j.LoggerFactory
import java.util.IdentityHashMap

private val log = LoggerFactory.getLogger("io.liquidsoftware.workflow.UseCase")

/**
 * Logs an exception nobody expected. [where] is the step that threw, or the part of the use case that did. Raised
 * errors are the application's to report, so they don't come here.
 */
internal fun logCrash(useCaseName: String, where: String?, cause: Throwable, withMessages: Boolean) {
  log.error("UseCase crashed name={} step={}", useCaseName, where ?: "none", if (withMessages) cause else cause.withoutMessages())
}

/** Stands in for an exception in logs, with the same stack trace, causes and suppressed exceptions. */
private class RedactedException(original: Throwable) : RuntimeException("${original.javaClass.name} (message redacted)") {
  init {
    stackTrace = original.stackTrace
  }

  override fun fillInStackTrace(): Throwable = this
  override fun toString(): String = message.orEmpty()
}

/** Exceptions can form a cycle, so each is copied once. */
private fun Throwable.withoutMessages(seen: MutableMap<Throwable, Throwable> = IdentityHashMap()): Throwable =
  seen[this] ?: RedactedException(this).also { copy ->
    seen[this] = copy
    cause?.let { val _ = copy.initCause(it.withoutMessages(seen)) }
    suppressed.forEach { copy.addSuppressed(it.withoutMessages(seen)) }
  }

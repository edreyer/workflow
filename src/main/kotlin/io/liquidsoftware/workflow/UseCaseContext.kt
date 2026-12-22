@file:MustUseReturnValues

package io.liquidsoftware.workflow

/**
 * Identifies a typed value stored in a [UseCaseContext].
 *
 * Keys compare by identity, so declare each key once and share it:
 *
 * ```kotlin
 * object Keys {
 *   val TENANT = Key<TenantId>("tenant")
 *   val FLAGS = Key<Set<String>>("flags")
 * }
 * ```
 *
 * Because the value type lives in the type parameter rather than in a `KClass`, generic types such
 * as `List<String>` keep their full type.
 *
 * @property name Diagnostic name, used in `toString` only.
 */
public class Key<T : Any>(public val name: String) {
  /**
   * Pairs this key with a value of its type, for [UseCaseContext.of]. As a member it takes
   * precedence over the standard `to`, so a value of the wrong type does not compile.
   */
  public infix fun to(value: T): Entry<T> = Entry(this, value)

  override fun toString(): String = "Key($name)"

  /** A key and a value of its type. */
  public class Entry<T : Any> internal constructor(public val key: Key<T>, public val value: T)
}

/**
 * Immutable, typed metadata about a request, such as a correlation ID or feature flags. Pass it when invoking the
 * use case, which reads it through [UseCaseScope.context].
 */
public class UseCaseContext private constructor(
  private val data: Map<Key<*>, Any>,
) {
  public constructor() : this(emptyMap())

  /** Returns the value stored for [key], or `null`. */
  @Suppress("UNCHECKED_CAST")
  public operator fun <T : Any> get(key: Key<T>): T? = data[key] as T?

  /** Returns `true` when a value is stored for [key]. */
  public operator fun contains(key: Key<*>): Boolean = key in data

  /** Returns a copy with [key] set to [value]. */
  public fun <T : Any> with(key: Key<T>, value: T): UseCaseContext = UseCaseContext(data + Pair(key, value))

  /** Returns a copy with every entry of [other] added; [other] wins on conflicts. */
  public operator fun plus(other: UseCaseContext): UseCaseContext =
    if (other.data.isEmpty()) this else UseCaseContext(data + other.data)

  override fun equals(other: Any?): Boolean = other is UseCaseContext && other.data == data
  override fun hashCode(): Int = data.hashCode()
  override fun toString(): String = "UseCaseContext(keys=${data.keys})"

  public companion object {
    /** Correlation ID for logs and summaries. */
    public val CORRELATION_ID: Key<String> = Key("correlationId")

    /** Builds a context from typed entries, written `key to value`. */
    public fun of(vararg entries: Key.Entry<*>): UseCaseContext =
      UseCaseContext(entries.associate { Pair(it.key, it.value) })
  }
}

/** The former name of [UseCaseContext]. */
@Deprecated("Renamed to UseCaseContext.", ReplaceWith("UseCaseContext"))
public typealias WorkflowContext = UseCaseContext

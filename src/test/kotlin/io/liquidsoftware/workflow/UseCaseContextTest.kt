package io.liquidsoftware.workflow

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UseCaseContextTest {

  private val flags = Key<Set<String>>("flags")
  private val tenant = Key<String>("tenant")

  @Test
  fun `stores and reads typed values including generic types`() {
    val context = UseCaseContext().with(flags, setOf("beta")).with(tenant, "acme")

    assertEquals(setOf("beta"), context[flags])
    assertEquals("acme", context[tenant])
    assertTrue(tenant in context)
  }

  @Test
  fun `keys compare by identity`() {
    val context = UseCaseContext().with(tenant, "acme")

    assertNull(context[Key<String>("tenant")])
    assertFalse(Key<String>("tenant") in context)
  }

  @Test
  fun `plus merges with the right side winning`() {
    val left = UseCaseContext.of(tenant to "left", flags to setOf("a"))
    val right = UseCaseContext.of(tenant to "right")

    val merged = left + right

    assertEquals("right", merged[tenant])
    assertEquals(setOf("a"), merged[flags])
  }

  @Test
  fun `contexts are immutable values`() {
    val empty = UseCaseContext()
    val _ = empty.with(tenant, "acme")

    assertNull(empty[tenant])
    assertEquals(UseCaseContext.of(tenant to "acme"), UseCaseContext().with(tenant, "acme"))
  }
}

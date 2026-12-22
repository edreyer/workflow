package io.liquidsoftware.workflow.docs

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every Kotlin example in the documentation must appear in a test in this package, line for line and ignoring
 * indentation. Exempt are recipes that say "Not compiled", and the README's named files, which
 * scripts/check-quickstart.sh runs.
 */
class DocSnippetsTest {
  private val pages = listOf(File("Readme.md"), File("docs/guide.md")) +
    File("docs/recipes").listFiles { file -> file.extension == "md" }.orEmpty().filterNot { "> Not compiled" in it.readText() }
  private val sources = File("src/test/kotlin/io/liquidsoftware/workflow/docs").listFiles().orEmpty()
    .map { file -> file.readLines().map(String::trim) }
  private val example = Regex("""(?:\*\*(\S+)\*\*\n\n)?```kotlin\n(.*?)\n```""", RegexOption.DOT_MATCHES_ALL)

  @Test
  fun `examples match tested code`() {
    val examples = pages.flatMap { page ->
      example.findAll(page.readText()).filter { it.groupValues[1].isEmpty() }.map { page.name to it.groupValues[2] }
    }
    val unknown = examples.filterNot { (_, code) -> sources.any { it.containsRun(code.lines().map(String::trim)) } }

    assertTrue(examples.size > 20, "found only ${examples.size} examples")
    assertEquals("", unknown.joinToString("\n\n") { (page, code) -> "$page:\n$code" })
  }

  private fun List<String>.containsRun(run: List<String>): Boolean =
    (0..size - run.size).any { start -> run.indices.all { this[start + it] == run[it] } }
}

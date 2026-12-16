package app.clapchat.app.trace

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps docs/FEATURE-MAP.md and the tests in step. Every row has an id in its "Test" column
 * (CC-EDIT-01); a test carries it in its name with underscores (CC_EDIT_01_splitCuts…). A row that is
 * done or partial needs at least one test; a test may not cite an id the map does not have.
 */
class FeatureMapTraceTest {
    data class Row(val id: String, val covered: Boolean)

    companion object {
        private val ROW_ID = Regex("""`(CC-[A-Z]+-\d{2})`""")
        private val TEST_FUN = Regex("""fun\s+`?(CC_\w+)`?\s*\(""")
        private val NAME_ID = Regex("""CC_([A-Z]+)_(\d{2})""")

        fun rows(map: String): List<Row> = map.lines().filter { it.startsWith("|") }.mapNotNull { line ->
            val cells = line.trim().trim('|').split('|')
            val id = ROW_ID.find(cells.last())?.groupValues?.get(1) ?: return@mapNotNull null
            // The third column is the app's status: **done**, **partial** or **missing**.
            val status = cells.getOrNull(2).orEmpty()
            Row(id, "**done**" in status || "**partial**" in status)
        }

        /** Ids cited by test function names, with where each one is cited. */
        fun citedIds(sources: Map<String, String>): Map<String, List<String>> = sources.flatMap { (file, text) ->
            TEST_FUN.findAll(text).flatMap { fn ->
                NAME_ID.findAll(fn.groupValues[1]).map { "CC-${it.groupValues[1]}-${it.groupValues[2]}" to "$file:${fn.groupValues[1]}" }
            }
        }.groupBy({ it.first }, { it.second })

        fun problems(map: String, sources: Map<String, String>): List<String> {
            val rows = rows(map)
            val cited = citedIds(sources)
            val ids = rows.map { it.id }
            return ids.groupBy { it }.filter { it.value.size > 1 }.keys.map { "$it is used by two rows" } +
                rows.filter { it.covered && it.id !in cited }.map { "${it.id} is done or partial but no test cites it" } +
                (cited.keys - ids.toSet()).map { "$it is cited by ${cited.getValue(it)} but is not in the map" }
        }

        private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

        fun testSources(): Map<String, String> = root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" && !it.name.startsWith(".") }
            // This file's own made-up samples below must not count as coverage.
            .filter { f -> f.isFile && f.extension == "kt" && f.name != "FeatureMapTraceTest.kt" }
            .filter { f -> Regex("/src/[A-Za-z]*[Tt]est/").containsMatchIn(f.invariantSeparatorsPath) }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
    }

    @Test fun everyDoneOrPartialRowHasATestAndEveryCitedIdIsInTheMap() {
        val map = File(root, "docs/FEATURE-MAP.md").readText()
        assertTrue(rows(map).size >= 60, "the map lost its id column")
        val found = problems(map, testSources())
        assertEquals(emptyList(), found, found.joinToString("\n"))
    }

    // The check itself, on a map and sources made up here.
    private val sample = """
        | Feature | Status | Clapchat | Evidence | Test |
        |---|---|---|---|---|
        | Split | n/s | **done** | x | `CC-EDIT-01` |
        | Trim | n/s | **partial** (handles) | x | `CC-EDIT-02` |
        | Curves | n/s | **missing** | x | `CC-EDIT-03` — to write with the feature |
    """.trimIndent()

    @Test fun aCoveredRowWithoutATestIsReported() {
        val found = problems(sample, mapOf("A.kt" to "@Test fun CC_EDIT_01_split() {}"))
        assertEquals(listOf("CC-EDIT-02 is done or partial but no test cites it"), found)
    }

    @Test fun aTestCitingAnUnknownIdIsReported() {
        val found = problems(sample, mapOf("A.kt" to "@Test fun CC_EDIT_01_CC_EDIT_02_both() {} @Test fun CC_EDIT_09_ghost() {}"))
        assertEquals(listOf("CC-EDIT-09 is cited by [A.kt:CC_EDIT_09_ghost] but is not in the map"), found)
    }

    @Test fun aMissingRowNeedsNoTestYet() {
        assertEquals(emptyList(), problems(sample, mapOf("A.kt" to "fun CC_EDIT_01_CC_EDIT_02_x() {}")))
    }
}

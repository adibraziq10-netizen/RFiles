package com.adib.rfiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileSearchEngineTest {
    private fun entry(
        name: String,
        directory: Boolean = false,
        size: Long = 0L,
        modified: Long = 0L
    ) = FileEntry(
        name = name,
        file = File("/test/$name"),
        isDirectory = directory,
        size = size,
        modifiedMs = modified
    )

    @Test
    fun exactMatchRanksAheadOfPrefixWordStartAndSubstring() {
        val values = listOf(
            entry("my-report.txt"),
            entry("report-backup.txt"),
            entry("annual report.txt"),
            entry("report.txt")
        )

        val result = FileSearchEngine.filterAndSort(values, "report", true, "name_asc")

        assertEquals(
            listOf("report.txt", "report-backup.txt", "annual report.txt", "my-report.txt"),
            result.map { it.name }
        )
    }

    @Test
    fun directoriesRankBeforeFilesWithinSameRelevance() {
        val values = listOf(entry("notes.txt"), entry("notes", directory = true))

        val result = FileSearchEngine.filterAndSort(values, "notes", true, "name_asc")

        assertEquals(listOf("notes", "notes.txt"), result.map { it.name })
    }

    @Test
    fun hiddenFilesAreExcludedUnlessEnabled() {
        val values = listOf(entry(".private"), entry("public"))

        val hidden = FileSearchEngine.filterAndSort(values, "", false, "name_asc")
        val shown = FileSearchEngine.filterAndSort(values, "", true, "name_asc")

        assertEquals(listOf("public"), hidden.map { it.name })
        assertTrue(shown.any { it.name == ".private" })
    }

    @Test
    fun sizeAndModifiedSortModesUseDescendingPrimaryKey() {
        val values = listOf(
            entry("small.txt", size = 1, modified = 30),
            entry("large.txt", size = 10, modified = 10),
            entry("medium.txt", size = 5, modified = 20)
        )

        val bySize = FileSearchEngine.filterAndSort(values, "", true, "size_desc")
        val byModified = FileSearchEngine.filterAndSort(values, "", true, "modified_desc")

        assertEquals(listOf("large.txt", "medium.txt", "small.txt"), bySize.map { it.name })
        assertEquals(listOf("small.txt", "medium.txt", "large.txt"), byModified.map { it.name })
    }

    @Test
    fun typeSortUsesExtensionThenName() {
        val values = listOf(entry("zeta.txt"), entry("alpha.jpg"), entry("beta.txt"))

        val result = FileSearchEngine.filterAndSort(values, "", true, "type")

        assertEquals(listOf("alpha.jpg", "beta.txt", "zeta.txt"), result.map { it.name })
    }

    @Test
    fun typeSortIgnoresLeadingDotsAndDirectoryNamesWithDots() {
        val values = listOf(
            entry("v1.2", directory = true),
            entry(".gitignore"),
            entry("alpha.aab")
        )

        val result = FileSearchEngine.filterAndSort(values, "", true, "type")

        assertEquals(listOf("v1.2", ".gitignore", "alpha.aab"), result.map { it.name })
    }

    @Test
    fun nativeOrderFastPathPreservesInputOrderAndDeduplicatesKeys() {
        val first = entry("z-last.txt")
        val duplicate = first.copy(name = "duplicate-label.txt")
        val values = listOf(first, entry("a-first.txt"), duplicate)

        val result = FileSearchEngine.filterAndSort(
            values, "", true, "name_asc", preserveNativeNameOrder = true
        )

        assertEquals(listOf("z-last.txt", "a-first.txt"), result.map { it.name })
    }

    @Test
    fun queryMatchingIsCaseInsensitiveAndTrimmed() {
        val values = listOf(entry("QuarterlyReport.PDF"), entry("notes.txt"))

        val result = FileSearchEngine.filterAndSort(values, "  QUARTERLY  ", true, "name_asc")

        assertEquals(listOf("QuarterlyReport.PDF"), result.map { it.name })
    }
}

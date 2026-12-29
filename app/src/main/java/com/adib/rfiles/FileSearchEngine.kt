package com.adib.rfiles

import java.util.Locale

/**
 * Pure Kotlin search/filter/sort pipeline.
 *
 * Kept independent from Android UI and storage APIs so its ordering rules can
 * be covered by fast JVM tests. The caller supplies candidates from either
 * the Rust filesystem scanner or an Android document provider.
 */
object FileSearchEngine {
    private val wordSeparator = Regex("[^\\p{L}\\p{N}]+")

    fun filterAndSort(
        candidates: List<FileEntry>,
        query: String,
        showHiddenFiles: Boolean,
        sortMode: String,
        preserveNativeNameOrder: Boolean = false
    ): List<FileEntry> {
        val foldedQuery = query.trim().lowercase(Locale.ROOT)
        val visible = candidates.asSequence()
            .filter { showHiddenFiles || !it.name.startsWith(".") }
            .filter { foldedQuery.isBlank() || it.foldedName.contains(foldedQuery) }

        if (foldedQuery.isBlank() && preserveNativeNameOrder && sortMode == "name_asc") {
            return visible.distinctBy { it.key }.toList()
        }

        val selectedComparator: Comparator<FileEntry> = when (sortMode) {
            "name_desc" -> compareByDescending<FileEntry> { it.foldedName }
            "size_desc" -> compareByDescending<FileEntry> { it.size }.thenBy { it.foldedName }
            "modified_desc" -> compareByDescending<FileEntry> { it.modifiedMs }.thenBy { it.foldedName }
            "type" -> compareBy<FileEntry> { fileExtension(it) }.thenBy { it.foldedName }
            else -> compareBy<FileEntry> { it.foldedName }
        }

        return visible
            .sortedWith(
                compareBy<FileEntry> { relevance(it, foldedQuery) }
                    .thenByDescending { it.isDirectory }
                    .then(selectedComparator)
            )
            .distinctBy { it.key }
            .toList()
    }

    private fun relevance(entry: FileEntry, query: String): Int {
        if (query.isBlank()) return 0

        val name = entry.foldedName
        val extensionIndex = name.lastIndexOf('.')
        val baseName = if (extensionIndex > 0) name.substring(0, extensionIndex) else name

        return when {
            name == query || baseName == query -> 0
            name.startsWith(query) -> 1
            name.split(wordSeparator).any { it.startsWith(query) } -> 2
            else -> 3
        }
    }

    private fun fileExtension(entry: FileEntry): String {
        if (entry.isDirectory) return ""
        val dot = entry.name.lastIndexOf('.')
        return if (dot > 0 && dot < entry.name.lastIndex) {
            entry.name.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
    }
}

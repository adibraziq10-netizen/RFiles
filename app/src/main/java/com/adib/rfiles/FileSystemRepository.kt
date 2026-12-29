package com.adib.rfiles

import org.json.JSONObject

/**
 * Owns the boundary between Android presentation code and the Rust filesystem engine.
 * Android SAF operations stay in Kotlin because they must go through ContentResolver.
 */
data class TreeScanResult(
    val entries: List<FileEntry>,
    val truncated: Boolean
)

private data class DecodedListing(
    val entries: List<FileEntry>,
    val truncated: Boolean
)

object FileSystemRepository {
    fun listDirectory(path: String): List<FileEntry> = decodeListing(RustCore.listDirectory(path)).entries

    fun scanTree(path: String, maxEntries: Int = 50_000): TreeScanResult {
        val result = decodeListing(RustCore.scanTree(path, maxEntries))
        return TreeScanResult(result.entries, result.truncated)
    }

    fun createDirectory(path: String): String = RustCore.createDirectory(path)
    fun createFile(path: String): String = RustCore.createFile(path)
    fun readText(path: String): String = RustCore.readText(path)
    fun writeText(path: String, content: String): String = RustCore.writeText(path, content)
    fun renamePath(source: String, destination: String): String = RustCore.renamePath(source, destination)
    fun deletePath(path: String): String = RustCore.deletePath(path)
    fun copyPath(source: String, destination: String): String = RustCore.copyPath(source, destination)
    fun movePath(source: String, destination: String): String = RustCore.movePath(source, destination)

    private fun decodeListing(raw: String): DecodedListing {
        val response = JSONObject(raw)
        val error = if (response.isNull("error")) {
            null
        } else {
            response.optString("error").takeIf { it.isNotBlank() }
        }
        if (error != null) throw IllegalStateException(error)
        val items = response.optJSONArray("entries")
        val entries = if (items == null) emptyList() else buildList(items.length()) {
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                add(
                    FileEntry(
                        name = item.getString("name"),
                        file = java.io.File(item.getString("path")),
                        isDirectory = item.getBoolean("is_directory"),
                        size = item.optLong("size", -1L),
                        modifiedMs = item.optLong("modified_ms", 0L)
                    )
                )
            }
        }
        return DecodedListing(entries, response.optBoolean("truncated", false))
    }
}

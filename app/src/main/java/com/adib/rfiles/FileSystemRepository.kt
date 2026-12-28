package com.adib.rfiles

import org.json.JSONObject

/**
 * Owns the boundary between Android presentation code and the Rust filesystem engine.
 * Android SAF operations stay in Kotlin because they must go through ContentResolver.
 */
object FileSystemRepository {
    fun listDirectory(path: String): List<FileEntry> = decodeListing(RustCore.listDirectory(path))

    fun scanTree(path: String, maxEntries: Int = 50_000): List<FileEntry> =
        decodeListing(RustCore.scanTree(path, maxEntries))

    fun createDirectory(path: String): String = RustCore.createDirectory(path)
    fun createFile(path: String): String = RustCore.createFile(path)
    fun readText(path: String): String = RustCore.readText(path)
    fun writeText(path: String, content: String): String = RustCore.writeText(path, content)
    fun renamePath(source: String, destination: String): String = RustCore.renamePath(source, destination)
    fun deletePath(path: String): String = RustCore.deletePath(path)
    fun copyPath(source: String, destination: String): String = RustCore.copyPath(source, destination)
    fun movePath(source: String, destination: String): String = RustCore.movePath(source, destination)

    private fun decodeListing(raw: String): List<FileEntry> {
        val response = JSONObject(raw)
        val error = response.optString("error").takeIf { it.isNotBlank() }
        if (error != null) throw IllegalStateException(error)
        val items = response.optJSONArray("entries") ?: return emptyList()
        return buildList(items.length()) {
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
    }
}

package com.adib.rfiles

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

object FileOps {
    const val TRASH_NAME = "Sampah RFiles"
    private val textExtensions = setOf(
        "txt", "md", "json", "xml", "csv", "log", "ini", "conf", "yml", "yaml", "toml", "properties",
        "html", "css", "js", "ts", "kt", "kts", "java", "py", "rs", "c", "h", "cpp", "sh", "sql", "gradle", "srt"
    )

    fun isText(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in textExtensions

    /** "foto.jpg" -> "foto (1).jpg" when the name is already taken. */
    fun availableTarget(folder: File, name: String, isDirectory: Boolean): File {
        var target = File(folder, name)
        val dot = if (isDirectory) -1 else name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var number = 1
        while (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            target = File(folder, "$base (${number++})$ext")
        }
        return target
    }

    /** Moves to the trash folder; items already in the trash are deleted for good. */
    fun trash(source: File, storageRoot: File): String {
        val bin = File(storageRoot, TRASH_NAME)
        if (source == bin || source.path.startsWith(bin.path + File.separator)) {
            return FileSystemRepository.deletePath(source.absolutePath)
        }
        if (!bin.isDirectory && !bin.mkdirs()) return "ERROR:Tidak dapat membuat folder sampah."
        val target = availableTarget(bin, source.name, source.isDirectory)
        return FileSystemRepository.movePath(source.absolutePath, target.absolutePath)
    }
}

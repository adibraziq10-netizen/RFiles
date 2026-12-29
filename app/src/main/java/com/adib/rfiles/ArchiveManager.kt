package com.adib.rfiles

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ZIP operations are kept outside the Activity so their safety rules can be tested on the JVM.
 */
object ArchiveManager {
    private const val MAX_ENTRIES = 10_000
    private const val MAX_EXTRACTED_BYTES = 512L * 1024 * 1024

    fun createZipArchive(source: File, destination: File) {
        require(source.exists()) { "Sumber tidak ditemukan." }
        require(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "File ZIP tujuan sudah ada."
        }
        require(!Files.isSymbolicLink(source.toPath())) {
            "Arsip tidak mengikuti symbolic link."
        }

        val sourceRoot = source.canonicalFile
        require(!sourceRoot.isDirectory || !destination.canonicalFile.toPath().startsWith(sourceRoot.toPath())) {
            "ZIP tidak boleh dibuat di dalam folder sumber."
        }

        try {
            ZipOutputStream(destination.outputStream().buffered()).use { zip ->
                var entryCount = 0
                val archiveRoot = if (sourceRoot.isDirectory) sourceRoot else sourceRoot.parentFile ?: sourceRoot

                fun addFile(file: File) {
                    require(++entryCount <= MAX_ENTRIES) { "Terlalu banyak item untuk dikompres." }
                    require(!Files.isSymbolicLink(file.toPath())) {
                        "Arsip tidak mengikuti symbolic link."
                    }
                    val canonicalFile = file.canonicalFile
                    require(canonicalFile.toPath().startsWith(sourceRoot.toPath())) {
                        "Item berada di luar folder sumber."
                    }
                    val relative = canonicalFile.relativeTo(archiveRoot).invariantSeparatorsPath

                    if (canonicalFile.isDirectory) {
                        if (relative.isNotEmpty()) {
                            zip.putNextEntry(ZipEntry("$relative/"))
                            zip.closeEntry()
                        }
                        val children = canonicalFile.listFiles()
                            ?: error("Tidak dapat membaca isi folder ${canonicalFile.name}.")
                        children.sortedBy { it.name.lowercase(Locale.ROOT) }.forEach(::addFile)
                    } else {
                        require(relative.isNotEmpty()) { "Nama file arsip tidak valid." }
                        zip.putNextEntry(ZipEntry(relative))
                        canonicalFile.inputStream().buffered().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }

                addFile(sourceRoot)
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    fun extractZipArchive(source: File, destination: File) {
        require(source.isFile && source.extension.equals("zip", ignoreCase = true)) {
            "File ZIP tidak valid."
        }
        require(destination.isDirectory) { "Folder tujuan tidak tersedia." }

        val root = destination.canonicalFile.toPath()
        var totalBytes = 0L
        var entryCount = 0

        ZipInputStream(source.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entryCount <= MAX_ENTRIES) { "Arsip memiliki terlalu banyak item." }

                val output = File(destination, entry.name).canonicalFile
                require(output.toPath().startsWith(root)) {
                    "Arsip berisi jalur file yang tidak aman."
                }

                if (entry.isDirectory) {
                    require(!output.exists() || output.isDirectory) {
                        "Tujuan sudah ada: ${entry.name}"
                    }
                    require(output.mkdirs() || output.isDirectory) {
                        "Tidak dapat membuat folder ${entry.name}"
                    }
                } else {
                    require(!Files.exists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "File tujuan sudah ada: ${entry.name}"
                    }
                    val parent = output.parentFile ?: error("Lokasi tujuan tidak valid.")
                    require(parent.mkdirs() || parent.isDirectory) {
                        "Tidak dapat membuat folder tujuan."
                    }

                    try {
                        output.outputStream().buffered().use { stream ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                totalBytes += count
                                require(totalBytes <= MAX_EXTRACTED_BYTES) {
                                    "Ukuran hasil ekstrak melewati batas aman 512 MB."
                                }
                                stream.write(buffer, 0, count)
                            }
                        }
                    } catch (error: Exception) {
                        output.delete()
                        throw error
                    }
                }
                zip.closeEntry()
            }
        }
    }
}

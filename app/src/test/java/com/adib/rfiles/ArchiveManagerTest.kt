package com.adib.rfiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveManagerTest {
    private fun withTempDirectory(block: (File) -> Unit) {
        val root = Files.createTempDirectory("rfiles-archive-test").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun folderArchiveExtractsContentsWithoutAddingAnExtraRootFolder() = withTempDirectory { root ->
        val source = File(root, "documents").apply { mkdir() }
        File(source, "note.txt").writeText("hello")
        File(source, "nested").mkdir()
        File(source, "nested/inside.txt").writeText("inside")

        val archive = File(root, "documents.zip")
        ArchiveManager.createZipArchive(source, archive)
        val destination = File(root, "extracted").apply { mkdir() }
        ArchiveManager.extractZipArchive(archive, destination)

        assertEquals("hello", File(destination, "note.txt").readText())
        assertEquals("inside", File(destination, "nested/inside.txt").readText())
        assertFalse(File(destination, "documents").exists())
    }

    @Test
    fun fileArchivePreservesTheOriginalFileName() = withTempDirectory { root ->
        val source = File(root, "single.txt").apply { writeText("payload") }
        val archive = File(root, "single.zip")
        ArchiveManager.createZipArchive(source, archive)
        val destination = File(root, "out").apply { mkdir() }

        ArchiveManager.extractZipArchive(archive, destination)

        assertEquals("payload", File(destination, "single.txt").readText())
    }

    @Test
    fun extractionRejectsZipSlipPaths() = withTempDirectory { root ->
        val archive = File(root, "unsafe.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("../outside.txt"))
            zip.write("unsafe".toByteArray())
            zip.closeEntry()
        }
        val destination = File(root, "out").apply { mkdir() }

        assertThrows(IllegalArgumentException::class.java) {
            ArchiveManager.extractZipArchive(archive, destination)
        }
        assertFalse(File(root, "outside.txt").exists())
    }

    @Test
    fun archiveCreationDoesNotOverwriteAnExistingDestination() = withTempDirectory { root ->
        val source = File(root, "source.txt").apply { writeText("source") }
        val archive = File(root, "archive.zip").apply { writeText("keep me") }

        assertThrows(IllegalArgumentException::class.java) {
            ArchiveManager.createZipArchive(source, archive)
        }
        assertEquals("keep me", archive.readText())
    }

    @Test
    fun archiveCreationRejectsASymbolicLinkSource() = withTempDirectory { root ->
        val target = File(root, "target.txt").apply { writeText("target") }
        val link = File(root, "link.txt")
        Files.createSymbolicLink(link.toPath(), target.toPath())

        assertThrows(IllegalArgumentException::class.java) {
            ArchiveManager.createZipArchive(link, File(root, "link.zip"))
        }
    }

    @Test
    fun archiveCreationRejectsDanglingDestinationSymbolicLinks() = withTempDirectory { root ->
        val source = File(root, "source.txt").apply { writeText("source") }
        val archive = File(root, "archive.zip")
        Files.createSymbolicLink(archive.toPath(), File(root, "missing-target").toPath())

        assertThrows(IllegalArgumentException::class.java) {
            ArchiveManager.createZipArchive(source, archive)
        }
        assertTrue(Files.isSymbolicLink(archive.toPath()))
    }
}

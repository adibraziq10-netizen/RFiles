package com.adib.rfiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

class FileOpsTest {
    private fun withTempDirectory(block: (File) -> Unit) {
        val root = Files.createTempDirectory("rfiles-fileops-test").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun isTextMatchesExtensionsRegardlessOfDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            assertTrue(FileOps.isText("CONFIG.INI"))
            assertTrue(FileOps.isText("notes.TXT"))
            assertTrue(FileOps.isText("build.gradle.kts"))
            assertFalse(FileOps.isText("photo.jpg"))
            assertFalse(FileOps.isText("txt"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun availableTargetSkipsExistingFilesDirectoriesAndDanglingSymlinks() = withTempDirectory { root ->
        File(root, "foto.jpg").writeText("a")
        File(root, "foto (1).jpg").writeText("b")
        val dangling = File(root, "foto (2).jpg")
        Files.createSymbolicLink(dangling.toPath(), File(root, "missing-target").toPath())

        val nextFile = FileOps.availableTarget(root, "foto.jpg", isDirectory = false)
        assertEquals("foto (3).jpg", nextFile.name)

        File(root, "v1.2").mkdir()
        val nextDir = FileOps.availableTarget(root, "v1.2", isDirectory = true)
        assertEquals("v1.2 (1)", nextDir.name)
    }
}

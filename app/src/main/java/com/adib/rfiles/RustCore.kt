package com.adib.rfiles

object RustCore {
    init { System.loadLibrary("rfiles_core") }

    external fun listDirectory(path: String): String
    external fun scanTree(path: String, maxEntries: Int): String
    external fun filterAndSort(entries: String, query: String): String

    external fun createDirectory(path: String): String
    external fun createFile(path: String): String
    external fun readText(path: String): String
    external fun writeText(path: String, content: String): String
    external fun renamePath(source: String, destination: String): String
    external fun deletePath(path: String): String
    external fun copyPath(source: String, destination: String): String
    external fun movePath(source: String, destination: String): String
}

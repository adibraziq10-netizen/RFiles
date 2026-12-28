package com.adib.rfiles

object RustCore {
    init { System.loadLibrary("rfiles_core") }

    /** Directory enumeration and recursive indexing are performed by the Rust core. */
    external fun listDirectory(path: String): String
    external fun scanTree(path: String, maxEntries: Int): String
    external fun filterAndSort(entries: String, query: String): String
}

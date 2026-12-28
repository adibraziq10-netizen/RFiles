package com.adib.rfiles

object RustCore {
    init { System.loadLibrary("rfiles_core") }

    external fun filterAndSort(entries: String, query: String): String
}

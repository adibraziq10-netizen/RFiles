package com.adib.rfiles

import android.net.Uri
import java.io.File
import java.util.Locale

data class FileEntry(
    val name: String,
    val uri: Uri? = null,
    val file: File? = null,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMs: Long = 0L
) {
    val key: String get() = file?.absolutePath ?: uri.toString()
    val foldedName: String = name.lowercase(Locale.ROOT)
}

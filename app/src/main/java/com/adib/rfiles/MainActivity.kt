package com.adib.rfiles

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.util.Locale
import android.util.LruCache
import androidx.core.content.FileProvider
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {
    private val thumbnailCache = object : LruCache<String, Bitmap>(6 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    private suspend fun scanFileTree(start: File, maxEntries: Int = 50_000): TreeScanResult =
        withContext(Dispatchers.IO) {
            FileSystemRepository.scanTree(start.absolutePath, maxEntries)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { RFilesApp() }
    }

    private fun openFileEntry(entry: FileEntry) {
        try {
            val contentUri = when {
                entry.file != null -> FileProvider.getUriForFile(this, "$packageName.fileprovider", entry.file)
                entry.uri != null -> entry.uri
                else -> return
            }
            val mime = entry.file?.extension?.takeIf { it.isNotBlank() }?.let {
                android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase())
            } ?: contentResolver.getType(contentUri) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(contentUri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, "Buka dengan"))
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "Tidak ada aplikasi untuk membuka file ini.", android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, e.localizedMessage ?: "File tidak dapat dibuka.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFileEntry(entry: FileEntry) {
        try {
            val uri = when {
                entry.file != null -> FileProvider.getUriForFile(this, "$packageName.fileprovider", entry.file)
                entry.uri != null -> entry.uri
                else -> return
            }
            val mime = entry.file?.extension?.takeIf { it.isNotBlank() }?.let {
                android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase())
            } ?: contentResolver.getType(uri) ?: "*/*"
            val intent = Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, "Bagikan file"))
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, e.localizedMessage ?: "Tidak dapat membagikan file.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun isImageFile(entry: FileEntry): Boolean =
        !entry.isDirectory && entry.name.substringAfterLast('.', "").lowercase() in
            setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    private fun decodeThumbnail(entry: FileEntry): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (entry.file != null) {
            BitmapFactory.decodeFile(entry.file.absolutePath, bounds)
        } else {
            val uri = entry.uri ?: return null
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 192) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return if (entry.file != null) {
            BitmapFactory.decodeFile(entry.file.absolutePath, options)
        } else {
            val uri = entry.uri ?: return null
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }
    }

    @Composable
    private fun FileThumbnail(entry: FileEntry) {
        val cacheKey = remember(entry.key, entry.size, entry.modifiedMs) {
            val file = entry.file
            if (file != null) "${entry.key}:${file.lastModified()}:${file.length()}"
            else "${entry.key}:${entry.size}"
        }
        var bitmap by remember(cacheKey) { mutableStateOf(thumbnailCache.get(cacheKey)) }
        LaunchedEffect(cacheKey) {
            if (bitmap == null) {
                val decoded = withContext(Dispatchers.IO) {
                    runCatching { decodeThumbnail(entry) }.getOrNull()
                }
                if (decoded != null) thumbnailCache.put(cacheKey, decoded)
                bitmap = decoded
            }
        }
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = entry.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(Icons.Default.Image, contentDescription = "Pratinjau gambar", modifier = Modifier.size(23.dp))
        }
    }

    private val searchWordSeparator = Regex("[^\\p{L}\\p{N}]+")
    private val maxTextBytes = 2 * 1024 * 1024

    private fun readLimitedText(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maxTextBytes) { "File teks terlalu besar. Batas editor 2 MB." }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun createZipArchive(source: File, destination: File) {
        require(source.exists()) { "Sumber tidak ditemukan." }
        require(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) { "File ZIP tujuan sudah ada." }
        require(!Files.isSymbolicLink(source.toPath())) { "Arsip tidak mengikuti symbolic link." }
        val sourceRoot = source.canonicalFile
        require(!source.isDirectory || !destination.canonicalFile.toPath().startsWith(sourceRoot.toPath())) {
            "ZIP tidak boleh dibuat di dalam folder sumber."
        }
        try {
            ZipOutputStream(destination.outputStream().buffered()).use { zip ->
                var entryCount = 0
                val sourceRoot = source.canonicalFile
                val archiveRoot = if (sourceRoot.isDirectory) sourceRoot else sourceRoot.parentFile ?: sourceRoot
                fun addFile(file: File) {
                    require(++entryCount <= 10000) { "Terlalu banyak item untuk dikompres." }
                    require(!Files.isSymbolicLink(file.toPath())) { "Arsip tidak mengikuti symbolic link." }
                    val canonicalFile = file.canonicalFile
                    val relative = canonicalFile.relativeTo(archiveRoot).invariantSeparatorsPath
                    if (canonicalFile.isDirectory) {
                        if (relative.isNotEmpty()) {
                            zip.putNextEntry(ZipEntry("$relative/"))
                            zip.closeEntry()
                        }
                        val children = canonicalFile.listFiles() ?: error("Tidak dapat membaca isi folder ${canonicalFile.name}.")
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

    private fun extractZipArchive(source: File, destination: File) {
        require(source.isFile && source.extension.equals("zip", ignoreCase = true)) { "File ZIP tidak valid." }
        require(destination.isDirectory) { "Folder tujuan tidak tersedia." }
        val root = destination.canonicalFile.toPath()
        var totalBytes = 0L
        var entryCount = 0
        ZipInputStream(source.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entryCount <= 10000) { "Arsip memiliki terlalu banyak item." }
                val output = File(destination, entry.name).canonicalFile
                require(output.toPath().startsWith(root)) { "Arsip berisi jalur file yang tidak aman." }
                if (entry.isDirectory) {
                    require(!output.exists() || output.isDirectory) { "Tujuan sudah ada: ${entry.name}" }
                    require(output.mkdirs() || output.isDirectory) { "Tidak dapat membuat folder ${entry.name}" }
                } else {
                    require(!Files.exists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) { "File tujuan sudah ada: ${entry.name}" }
                    val parent = output.parentFile ?: error("Lokasi tujuan tidak valid.")
                    require(parent.mkdirs() || parent.isDirectory) { "Tidak dapat membuat folder tujuan." }
                    output.outputStream().buffered().use { stream ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            totalBytes += count
                            require(totalBytes <= 512L * 1024 * 1024) { "Ukuran hasil ekstrak melewati batas aman 512 MB." }
                            stream.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    @Composable
    private fun RFilesApp() {
        val storagePreferences = remember { getSharedPreferences("rfiles_storage", MODE_PRIVATE) }
        val restoredTreeUri = remember {
            val saved = storagePreferences.getString("selected_tree_uri", null)?.let(Uri::parse)
            val hasGrant = saved != null && contentResolver.persistedUriPermissions.any {
                it.uri == saved && it.isReadPermission
            }
            if (hasGrant) saved else {
                if (saved != null) storagePreferences.edit().remove("selected_tree_uri").apply()
                null
            }
        }
        var treeUri by remember { mutableStateOf(restoredTreeUri) }
        var currentUri by remember { mutableStateOf(restoredTreeUri) }
        var currentFile by remember { mutableStateOf<File?>(null) }
        var filePathStack by remember { mutableStateOf(emptyList<File>()) }
        var pathStack by remember { mutableStateOf(restoredTreeUri?.let { listOf(it) } ?: emptyList()) }
        var entries by remember { mutableStateOf(listOf<FileEntry>()) }
        var visibleEntries by remember { mutableStateOf(listOf<FileEntry>()) }
        var searching by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        var debouncedQuery by remember { mutableStateOf("") }
        var showHiddenFiles by remember { mutableStateOf(false) }
        var sortMode by remember { mutableStateOf("name_asc") }
        var viewOptionsExpanded by remember { mutableStateOf(false) }
        var fileSearchIndex by remember { mutableStateOf<Map<String, TreeScanResult>>(emptyMap()) }
        var searchTruncated by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var allFilesGranted by remember { mutableStateOf(hasAllFilesAccess()) }
        var showPermissionDialog by remember { mutableStateOf(false) }
        var folderLoadJob by remember { mutableStateOf<Job?>(null) }
        var actionTarget by remember { mutableStateOf<FileEntry?>(null) }
        var createMenuExpanded by remember { mutableStateOf(false) }
        var dialogMode by remember { mutableStateOf("") }
        var dialogName by remember { mutableStateOf("") }
        var editorText by remember { mutableStateOf("") }
        var editorTarget by remember { mutableStateOf<FileEntry?>(null) }
        var clipboardEntry by remember { mutableStateOf<FileEntry?>(null) }
        var clipboardIsCut by remember { mutableStateOf(false) }
        var clipboardParentUri by remember { mutableStateOf<Uri?>(null) }
        var selectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

        val allFilesSettings = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) {
            allFilesGranted = hasAllFilesAccess()
            if (!allFilesGranted && currentUri == null) {
                currentFile = null
                filePathStack = emptyList()
            }
        }
        fun openAllFilesSettings() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                runCatching { allFilesSettings.launch(intent) }.onFailure {
                    allFilesSettings.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                allFilesGranted = true
            }
        }

        fun openStandardFolder(relativePath: String) {
            if (!allFilesGranted) {
                openAllFilesSettings()
                return
            }
            val root = Environment.getExternalStorageDirectory()
            val folder = root.resolve(relativePath)
            if (!folder.isDirectory) {
                android.widget.Toast.makeText(this@MainActivity, "Folder belum tersedia.", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            query = ""
            debouncedQuery = ""
            currentUri = null
            treeUri = null
            pathStack = emptyList()
            currentFile = folder
            filePathStack = if (folder == root) listOf(root) else listOf(root, folder)
        }

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                val persisted = runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }.isSuccess
                if (persisted) {
                    storagePreferences.edit().putString("selected_tree_uri", uri.toString()).apply()
                } else {
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        "Izin folder hanya berlaku sementara. Pilih ulang jika aplikasi dimulai kembali.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    storagePreferences.edit().remove("selected_tree_uri").apply()
                }
                query = ""
                debouncedQuery = ""
                treeUri = uri
                currentUri = uri
                currentFile = null
                filePathStack = emptyList()
                pathStack = listOf(uri)
            }
        }

        fun navigateBack() {
            if (selectedKeys.isNotEmpty()) {
                selectedKeys = emptySet()
                return
            }
            query = ""
            debouncedQuery = ""
            if (currentFile != null) {
                if (filePathStack.size > 1) {
                    filePathStack = filePathStack.dropLast(1)
                    currentFile = filePathStack.last()
                } else {
                    currentFile = null
                    filePathStack = emptyList()
                }
            } else if (currentUri != null) {
                if (pathStack.size > 1) {
                    pathStack = pathStack.dropLast(1)
                    currentUri = pathStack.last()
                } else {
                    currentUri = null
                    treeUri = null
                    pathStack = emptyList()
                }
            }
        }

        BackHandler(enabled = currentFile != null || currentUri != null || selectedKeys.isNotEmpty()) {
            navigateBack()
        }

        fun loadFileFolder(folder: File) {
            folderLoadJob?.cancel()
            loading = true
            error = null
            folderLoadJob = lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (!folder.exists() || !folder.isDirectory || !folder.canRead()) throw SecurityException("Folder tidak dapat diakses.")
                        FileSystemRepository.listDirectory(folder.absolutePath)
                    }
                }
                if (currentFile == folder) {
                    result.onSuccess { entries = it }.onFailure { error = it.localizedMessage ?: "Tidak dapat membaca folder ini" }
                    loading = false
                }
            }
        }

        fun loadFolder(folder: Uri) {
            folderLoadJob?.cancel()
            loading = true
            error = null
            folderLoadJob = lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val docId = DocumentsContract.getDocumentId(folder)
                        val accessTree = treeUri ?: folder
                        val children = DocumentsContract.buildChildDocumentsUriUsingTree(accessTree, docId)
                        val found = mutableListOf<FileEntry>()
                        val cursor = contentResolver.query(
                            children,
                            arrayOf(
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE,
                                DocumentsContract.Document.COLUMN_SIZE,
                                DocumentsContract.Document.COLUMN_LAST_MODIFIED
                            ),
                            null, null, null
                        ) ?: error("Penyedia penyimpanan tidak dapat membaca folder ini")
                        cursor.use {
                            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                            val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                            val modifiedCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            while (cursor.moveToNext()) {
                                val id = cursor.getString(idCol)
                                val name = cursor.getString(nameCol) ?: "Unnamed"
                                val mime = cursor.getString(mimeCol)
                                val size = if (cursor.isNull(sizeCol)) 0L else cursor.getLong(sizeCol)
                                val modifiedMs = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
                                val uri = DocumentsContract.buildDocumentUriUsingTree(accessTree, id)
                                found += FileEntry(name = name, uri = uri, isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR, size = size, modifiedMs = modifiedMs)
                            }
                        }
                        found
                    }
                }
                if (currentUri == folder) {
                    result.onSuccess { entries = it }
                        .onFailure { error = it.localizedMessage ?: "Tidak dapat membaca folder ini" }
                    loading = false
                }
            }
        }

        LaunchedEffect(currentUri, currentFile) {
            folderLoadJob?.cancel()
            if (currentFile != null || currentUri != null) loading = true
            when {
                currentFile != null -> loadFileFolder(currentFile!!)
                currentUri != null -> loadFolder(currentUri!!)
                else -> {
                    entries = emptyList()
                    visibleEntries = emptyList()
                    loading = false
                }
            }
        }

        LaunchedEffect(query) {
            searching = true
            delay(250L)
            debouncedQuery = query
        }

        // Build a bounded filesystem index once for each searched folder.
        LaunchedEffect(query, currentFile, currentUri) {
            selectedKeys = emptySet()
            actionTarget = null
        }

        LaunchedEffect(debouncedQuery, treeUri, currentUri, currentFile, entries, showHiddenFiles, sortMode) {
            val term = debouncedQuery.trim()

            // Show matches from the open folder immediately while the deeper index is scanned.
            // This avoids an empty-looking search screen during the first, uncached search.
            if (term.isNotBlank() && currentFile != null) {
                visibleEntries = entries.asSequence()
                    .filter { it.name.contains(term, ignoreCase = true) }
                    .sortedWith(compareByDescending<FileEntry> { it.isDirectory }.thenBy { it.foldedName })
                    .distinctBy { it.key }
                    .toList()
            }

            searchTruncated = false
            val candidates = if (term.isBlank()) {
                entries
            } else if (currentFile != null) {
                val folder = currentFile!!
                val cacheKey = folder.absolutePath
                val scan = fileSearchIndex[cacheKey] ?: scanFileTree(folder).also {
                    fileSearchIndex = (fileSearchIndex + (cacheKey to it)).entries.toList().takeLast(2).associate { it.toPair() }
                }
                searchTruncated = scan.truncated
                scan.entries
            } else {
                withContext(Dispatchers.IO) {
                    val root = treeUri
                    val providerResults = if (root != null) runCatching {
                        val authority = root.authority ?: error("Missing storage authority")
                        val searchUri = DocumentsContract.buildSearchDocumentsUri(
                            authority, DocumentsContract.getTreeDocumentId(root), term
                        )
                        val found = mutableListOf<FileEntry>()
                        val cursor = contentResolver.query(
                            searchUri,
                            arrayOf(
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE,
                                DocumentsContract.Document.COLUMN_SIZE,
                                DocumentsContract.Document.COLUMN_LAST_MODIFIED
                            ),
                            null, null, null
                        ) ?: error("Search is not supported by this storage provider")
                        cursor.use {
                            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                            val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                            val modifiedCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            while (cursor.moveToNext()) {
                                val id = cursor.getString(idCol)
                                val name = cursor.getString(nameCol) ?: "Unnamed"
                                val mime = cursor.getString(mimeCol)
                                val size = if (cursor.isNull(sizeCol)) 0L else cursor.getLong(sizeCol)
                                val modifiedMs = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
                                found += FileEntry(
                                    name = name,
                                    uri = DocumentsContract.buildDocumentUriUsingTree(root, id),
                                    isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                                    size = size,
                                    modifiedMs = modifiedMs
                                )
                            }
                        }
                        found
                    }.getOrNull() else null
                    providerResults ?: entries
                }
            }

            val displayedCandidates = candidates.filter { showHiddenFiles || !it.name.startsWith(".") }
            val foldedTerm = term.lowercase(Locale.ROOT)
            val selectedComparator: Comparator<FileEntry> = when (sortMode) {
                "name_desc" -> compareByDescending<FileEntry> { it.foldedName }
                "size_desc" -> compareByDescending<FileEntry> { it.size }.thenBy { it.foldedName }
                "modified_desc" -> compareByDescending<FileEntry> { it.modifiedMs }.thenBy { it.foldedName }
                "type" -> compareBy<FileEntry> {
                    it.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                }.thenBy { it.foldedName }
                else -> compareBy<FileEntry> { it.foldedName }
            }
            val relevanceComparator = compareBy<FileEntry> { entry ->
                when {
                    foldedTerm.isBlank() -> 0
                    entry.foldedName == foldedTerm -> 0
                    entry.foldedName.startsWith(foldedTerm) -> 1
                    entry.foldedName.split(searchWordSeparator)
                        .any { word -> word.startsWith(foldedTerm) } -> 2
                    else -> 3
                }
            }
            visibleEntries = withContext(Dispatchers.Default) {
                val filtered = displayedCandidates.asSequence()
                    .filter { foldedTerm.isBlank() || it.foldedName.contains(foldedTerm) }
                if (foldedTerm.isBlank() && currentFile != null && sortMode == "name_asc") {
                    // Rust already returns native filesystem listings in this exact order.
                    // Preserve that order instead of sorting the same entries again in Kotlin.
                    filtered.distinctBy { it.key }.toList()
                } else {
                    filtered
                        .sortedWith(
                            relevanceComparator
                                .thenByDescending { it.isDirectory }
                                .then(selectedComparator)
                        )
                        .distinctBy { it.key }
                        .toList()
                }
            }
            searching = query != debouncedQuery
        }

        fun refreshCurrentFolder() {
            fileSearchIndex = emptyMap()
            currentFile?.let { loadFileFolder(it) }
            currentUri?.let { loadFolder(it) }
        }

        fun runFileOperation(operation: () -> String, successMessage: String, onSuccess: () -> Unit = {}) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching(operation) }
                result.onSuccess { status ->
                    if (status == "OK") {
                        android.widget.Toast.makeText(this@MainActivity, successMessage, android.widget.Toast.LENGTH_SHORT).show()
                        onSuccess()
                        refreshCurrentFolder()
                    } else {
                        android.widget.Toast.makeText(this@MainActivity, status.removePrefix("ERROR:"), android.widget.Toast.LENGTH_LONG).show()
                    }
                }.onFailure {
                    android.widget.Toast.makeText(this@MainActivity, it.localizedMessage ?: "Operasi gagal.", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }

        fun createItem(isDirectory: Boolean) {
            val name = dialogName.trim()
            if (name.isBlank() || name == "." || name == ".." || name.contains('/')) {
                android.widget.Toast.makeText(this@MainActivity, "Nama tidak valid.", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val parentFile = currentFile
            val parentUri = currentUri
            if (parentFile == null && parentUri == null) return
            dialogMode = ""
            runFileOperation({
                if (parentFile != null) {
                    val target = parentFile.resolve(name)
                    if (isDirectory) FileSystemRepository.createDirectory(target.absolutePath) else FileSystemRepository.createFile(target.absolutePath)
                } else {
                    val mime = if (isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "text/plain"
                    val created = DocumentsContract.createDocument(contentResolver, parentUri!!, mime, name)
                    if (created != null) "OK" else "ERROR:Provider gagal membuat item"
                }
            }, if (isDirectory) "Folder dibuat." else "File dibuat.")
        }

        fun pasteClipboard() {
            val source = clipboardEntry ?: return
            val destinationFile = currentFile
            val destinationUri = currentUri
            val isCut = clipboardIsCut
            val sourceParentUri = clipboardParentUri
            val sourceKey = source.key
            if (destinationFile == null && destinationUri == null) return
            runFileOperation({
                when {
                    source.file != null && destinationFile != null -> {
                        val destination = destinationFile.resolve(source.name)
                        if (destination.absolutePath == source.file.absolutePath ||
                            destination.absolutePath.startsWith(source.file.absolutePath + File.separator)) {
                            "ERROR:Tujuan tidak valid"
                        } else if (isCut) FileSystemRepository.movePath(source.file.absolutePath, destination.absolutePath)
                        else FileSystemRepository.copyPath(source.file.absolutePath, destination.absolutePath)
                    }
                    source.uri != null && destinationUri != null -> {
                        val result = if (isCut) {
                            DocumentsContract.moveDocument(contentResolver, source.uri, sourceParentUri ?: error("Lokasi asal tidak diketahui"), destinationUri)
                        } else {
                            DocumentsContract.copyDocument(contentResolver, source.uri, destinationUri)
                        }
                        if (result != null) "OK" else "ERROR:Provider tidak mendukung operasi ini"
                    }
                    else -> "ERROR:Salin antar jenis penyimpanan belum didukung"
                }
            }, if (isCut) "Item dipindahkan." else "Item disalin.") {
                if (isCut && clipboardEntry?.key == sourceKey && clipboardIsCut) clipboardEntry = null
            }
        }

        fun openTextEditor(entry: FileEntry) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (entry.file != null) {
                            require(entry.file.length() <= maxTextBytes) { "File teks terlalu besar. Batas editor 2 MB." }
                            val raw = FileSystemRepository.readText(entry.file.absolutePath)
                            if (!raw.startsWith("OK\n")) error(raw.removePrefix("ERROR:"))
                            raw.substring(3)
                        } else {
                            val uri = entry.uri ?: error("File tidak tersedia")
                            contentResolver.openInputStream(uri)?.use { readLimitedText(it) }
                                ?: error("Tidak dapat membaca file")
                        }
                    }
                }
                result.onSuccess {
                    editorTarget = entry
                    editorText = it
                    dialogMode = "edit_text"
                }.onFailure {
                    android.widget.Toast.makeText(this@MainActivity, it.localizedMessage ?: "Tidak dapat membaca file.", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }

        fun renameSelected() {
            val target = actionTarget ?: return
            val name = dialogName.trim()
            if (name.isBlank() || name == "." || name == ".." || name.contains('/')) {
                android.widget.Toast.makeText(this@MainActivity, "Nama tidak valid.", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            dialogMode = ""
            runFileOperation({
                if (target.file != null) {
                    val destination = target.file.parentFile?.resolve(name) ?: error("Path tidak valid")
                    FileSystemRepository.renamePath(target.file.absolutePath, destination.absolutePath)
                } else {
                    val renamed = target.uri?.let { DocumentsContract.renameDocument(contentResolver, it, name) }
                    if (renamed != null) "OK" else "ERROR:Provider gagal mengubah nama"
                }
            }, "Nama berhasil diubah.")
            actionTarget = null
        }

        fun deleteMultipleSelected() {
            val targets = visibleEntries.filter { it.key in selectedKeys }
            if (targets.isEmpty()) { dialogMode = ""; return }
            selectedKeys = emptySet()
            dialogMode = ""
            runFileOperation({
                for (target in targets) {
                    val status = when {
                        target.file != null -> FileSystemRepository.deletePath(target.file.absolutePath)
                        target.uri != null && DocumentsContract.deleteDocument(contentResolver, target.uri) -> "OK"
                        else -> "ERROR:Gagal menghapus ${target.name}"
                    }
                    if (status != "OK") return@runFileOperation status
                }
                "OK"
            }, "${targets.size} item dihapus.")
        }

        fun deleteSelected() {
            val target = actionTarget ?: return
            dialogMode = ""
            runFileOperation({
                if (target.file != null) FileSystemRepository.deletePath(target.file.absolutePath)
                else if (target.uri != null && DocumentsContract.deleteDocument(contentResolver, target.uri)) "OK"
                else "ERROR:Provider gagal menghapus item"
            }, "Item dihapus.")
            actionTarget = null
        }

        val colorScheme = if (isSystemInDarkTheme()) {
            darkColorScheme(
                primary = androidx.compose.ui.graphics.Color(0xFFB7C8FF),
                onPrimary = androidx.compose.ui.graphics.Color(0xFF243A68),
                secondary = androidx.compose.ui.graphics.Color(0xFFB8D8D0),
                background = androidx.compose.ui.graphics.Color(0xFF0B0F14),
                onBackground = androidx.compose.ui.graphics.Color(0xFFE4E8F0),
                surface = androidx.compose.ui.graphics.Color(0xFF151B23),
                onSurface = androidx.compose.ui.graphics.Color(0xFFE4E8F0),
                surfaceVariant = androidx.compose.ui.graphics.Color(0xFF202936)
            )
        } else {
            lightColorScheme(
                primary = androidx.compose.ui.graphics.Color(0xFF405B91),
                onPrimary = androidx.compose.ui.graphics.Color.White,
                secondary = androidx.compose.ui.graphics.Color(0xFF536B67),
                background = androidx.compose.ui.graphics.Color(0xFFF6F7FB),
                onBackground = androidx.compose.ui.graphics.Color(0xFF1A1C20),
                surface = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
                onSurface = androidx.compose.ui.graphics.Color(0xFF1A1C20),
                surfaceVariant = androidx.compose.ui.graphics.Color(0xFFE8ECF5)
            )
        }
        MaterialTheme(colorScheme = colorScheme) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 20.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(Modifier.size(46.dp), shape = RoundedCornerShape(15.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.FolderCopy, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(25.dp))
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("RFiles", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text(
                                if (currentFile == null && currentUri == null) "Pengelola file Android" else "Jelajahi penyimpanan",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { showPermissionDialog = true }) {
                            Icon(Icons.Default.Settings, "Pengaturan izin")
                        }
                    }
                    if (currentFile != null || currentUri != null) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("Cari file dan folder") },
                            leadingIcon = { Icon(Icons.Default.Search, null) },
                            trailingIcon = {
                                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                    Icon(Icons.Default.Close, "Hapus pencarian")
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(18.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                focusedContainerColor = MaterialTheme.colorScheme.surface
                            )
                        )
                        Spacer(Modifier.height(14.dp))
                    }

if (currentUri == null && currentFile == null) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            item {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(28.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                                ) {
                                    Column(Modifier.padding(22.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text("RFILES  •  FILE MANAGER", color = MaterialTheme.colorScheme.primary,
                                                    style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                                Spacer(Modifier.height(8.dp))
                                                Text("Semua file,\nsatu kendali.", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                                            }
                                            Surface(Modifier.size(64.dp), shape = RoundedCornerShape(22.dp),
                                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Icon(Icons.Default.FolderSpecial, null, tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.size(36.dp))
                                                }
                                            }
                                        }
                                        Spacer(Modifier.height(14.dp))
                                        Text(
                                            if (allFilesGranted) "Penyimpanan siap dijelajahi. Pilih lokasi atau kategori di bawah."
                                            else "Kelola file di perangkat, atau pilih folder tertentu tanpa memberikan akses luas.",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Spacer(Modifier.height(18.dp))
                                        Button(
                                            onClick = {
                                                if (allFilesGranted) {
                                                    val root = Environment.getExternalStorageDirectory()
                                                    currentFile = root
                                                    filePathStack = listOf(root)
                                                } else openAllFilesSettings()
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(16.dp),
                                            contentPadding = PaddingValues(vertical = 14.dp)
                                        ) {
                                            Icon(Icons.Default.FolderOpen, null)
                                            Spacer(Modifier.width(9.dp))
                                            Text(if (allFilesGranted) "Jelajahi penyimpanan" else "Aktifkan akses file")
                                        }
                                        if (!allFilesGranted) {
                                            TextButton(onClick = { picker.launch(null) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                                                Text("Pilih folder tertentu saja")
                                            }
                                        }
                                    }
                                }
                            }
                            if (allFilesGranted) {
                                item {
                                    val root = Environment.getExternalStorageDirectory()
                                    val total = root.totalSpace
                                    val free = root.usableSpace
                                    val used = (total - free).coerceAtLeast(0L)
                                    val progress = if (total > 0L) (used.toFloat() / total).coerceIn(0f, 1f) else 0f
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(22.dp),
                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                    ) {
                                        Column(Modifier.padding(18.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Column(Modifier.weight(1f)) {
                                                    Text("Penyimpanan internal", fontWeight = FontWeight.SemiBold)
                                                    Spacer(Modifier.height(4.dp))
                                                    Text("${formatSize(used)} digunakan dari ${formatSize(total)}",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Icon(Icons.Default.Storage, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                                            }
                                            Spacer(Modifier.height(14.dp))
                                            LinearProgressIndicator(
                                                progress = progress,
                                                modifier = Modifier.fillMaxWidth().height(7.dp),
                                                color = MaterialTheme.colorScheme.primary,
                                                trackColor = MaterialTheme.colorScheme.surfaceVariant
                                            )
                                        }
                                    }
                                }
                                item { Text("Akses cepat", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        QuickAccessCard("Unduhan", "File yang diunduh", Icons.Default.Download, Modifier.weight(1f)) {
                                            openStandardFolder(Environment.DIRECTORY_DOWNLOADS)
                                        }
                                        QuickAccessCard("Dokumen", "File dokumen", Icons.Default.Description, Modifier.weight(1f)) {
                                            openStandardFolder(Environment.DIRECTORY_DOCUMENTS)
                                        }
                                    }
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        QuickAccessCard("Gambar", "Foto dan gambar", Icons.Default.Image, Modifier.weight(1f)) {
                                            openStandardFolder(Environment.DIRECTORY_PICTURES)
                                        }
                                        QuickAccessCard("Video", "Koleksi video", Icons.Default.Movie, Modifier.weight(1f)) {
                                            openStandardFolder(Environment.DIRECTORY_MOVIES)
                                        }
                                    }
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        QuickAccessCard("Musik", "File audio", Icons.Default.MusicNote, Modifier.weight(1f)) {
                                            openStandardFolder(Environment.DIRECTORY_MUSIC)
                                        }
                                        QuickAccessCard("Kamera", "Foto kamera", Icons.Default.PhotoCamera, Modifier.weight(1f)) {
                                            openStandardFolder(Environment.DIRECTORY_DCIM)
                                        }
                                    }
                                }
                            } else {
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        QuickAccessCard("Pilih folder", "Akses manual", Icons.Default.FolderOpen, Modifier.weight(1f)) {
                                            picker.launch(null)
                                        }
                                        QuickAccessCard("Izin aplikasi", "Kelola akses", Icons.Default.Settings, Modifier.weight(1f)) {
                                            showPermissionDialog = true
                                        }
                                    }
                                }
                            }
                            item {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(20.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                ) {
                                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.TipsAndUpdates, null, tint = MaterialTheme.colorScheme.primary)
                                        Spacer(Modifier.width(12.dp))
                                        Column {
                                            Text("Pencarian cepat", fontWeight = FontWeight.SemiBold)
                                            Text("Saat membuka folder, pencarian dapat menelusuri isi subfolder di lokasi tersebut.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                        } else {
                        val currentFolderTitle = currentFile?.name?.takeIf { it.isNotBlank() }
                            ?: currentUri?.let { runCatching { DocumentsContract.getDocumentId(it).substringAfterLast(':') }.getOrNull() }
                            ?: "Folder terpilih"
                        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { navigateBack() }) {
                                Icon(Icons.Default.ArrowBack, "Kembali")
                            }
                            Column(Modifier.weight(1f)) {
                                Text(if (selectedKeys.isEmpty()) currentFolderTitle else "${selectedKeys.size} dipilih", style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1)
                                Text(
                                    buildString {
                                        append(if (searching) "Sedang mencari…" else "${visibleEntries.size} item")
                                        if (searchTruncated) append(" • hasil dibatasi 50.000 item")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (searchTruncated) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (clipboardEntry != null) {
                                IconButton(onClick = { pasteClipboard() }) {
                                    Icon(Icons.Default.ContentPaste, "Tempel")
                                }
                            }
                            Box {
                                IconButton(onClick = { createMenuExpanded = true }) {
                                    Icon(Icons.Default.Add, "Buat file atau folder")
                                }
                                DropdownMenu(
                                    expanded = createMenuExpanded,
                                    onDismissRequest = { createMenuExpanded = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Folder baru") },
                                        leadingIcon = { Icon(Icons.Default.CreateNewFolder, null) },
                                        onClick = {
                                            createMenuExpanded = false
                                            dialogName = ""
                                            dialogMode = "create_folder"
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("File teks baru") },
                                        leadingIcon = { Icon(Icons.Default.NoteAdd, null) },
                                        onClick = {
                                            createMenuExpanded = false
                                            dialogName = ""
                                            dialogMode = "create_file"
                                        }
                                    )
                                }
                            }
                            Box {
                                IconButton(onClick = { viewOptionsExpanded = true }) {
                                    Icon(Icons.Default.Sort, "Urutkan dan tampilan")
                                }
                                DropdownMenu(
                                    expanded = viewOptionsExpanded,
                                    onDismissRequest = { viewOptionsExpanded = false }
                                ) {
                                    DropdownMenuItem(text = { Text("Nama: A ke Z") }, onClick = { sortMode = "name_asc"; viewOptionsExpanded = false })
                                    DropdownMenuItem(text = { Text("Nama: Z ke A") }, onClick = { sortMode = "name_desc"; viewOptionsExpanded = false })
                                    DropdownMenuItem(text = { Text("Ukuran terbesar") }, onClick = { sortMode = "size_desc"; viewOptionsExpanded = false })
                                    DropdownMenuItem(text = { Text("Terakhir diubah") }, onClick = { sortMode = "modified_desc"; viewOptionsExpanded = false })
                                    DropdownMenuItem(text = { Text("Jenis file") }, onClick = { sortMode = "type"; viewOptionsExpanded = false })
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text(if (showHiddenFiles) "Sembunyikan file tersembunyi" else "Tampilkan file tersembunyi") },
                                        leadingIcon = { Icon(if (showHiddenFiles) Icons.Default.VisibilityOff else Icons.Default.Visibility, null) },
                                        onClick = { showHiddenFiles = !showHiddenFiles; viewOptionsExpanded = false }
                                    )
                                }
                            }
                            IconButton(onClick = {
                                fileSearchIndex = emptyMap()
                                if (currentFile != null) loadFileFolder(currentFile!!)
                                else currentUri?.let { loadFolder(it) }
                            }) {
                                Icon(Icons.Default.Refresh, "Muat ulang")
                            }
                            if (selectedKeys.isNotEmpty()) {
                                IconButton(onClick = { dialogMode = "bulk_delete_confirm" }) {
                                    Icon(Icons.Default.Delete, "Hapus pilihan", tint = MaterialTheme.colorScheme.error)
                                }
                                IconButton(onClick = { selectedKeys = emptySet() }) {
                                    Icon(Icons.Default.Close, "Batalkan pilihan")
                                }
                            }
                            IconButton(onClick = { picker.launch(null) }) {
                                Icon(Icons.Default.FolderOpen, "Ganti folder")
                            }
                        }
                        when {
                            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                            error != null -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                Text(error!!, color = MaterialTheme.colorScheme.error)
                            }
                            visibleEntries.isEmpty() -> Box(Modifier.fillMaxWidth().weight(1f),
                                contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Default.SearchOff, null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(46.dp))
                                    Spacer(Modifier.height(12.dp))
                                    Text(if (query.isBlank()) "Folder ini masih kosong" else "Tidak ada hasil",
                                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(if (query.isBlank()) "File di sini akan muncul." else "Coba kata kunci lain.",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            else -> LazyColumn(
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(bottom = 28.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                items(visibleEntries, key = { it.key }) { file ->
                                    Row(
                                        Modifier.fillMaxWidth().clickable {
                                            if (selectedKeys.isNotEmpty()) {
                                                selectedKeys = if (file.key in selectedKeys) selectedKeys - file.key else selectedKeys + file.key
                                            } else if (file.isDirectory) {
                                                query = ""
                                                debouncedQuery = ""
                                                if (file.file != null) {
                                                    val base = currentFile
                                                    val additions = mutableListOf<File>()
                                                    var node: File? = file.file
                                                    while (node != null && node != base) {
                                                        additions.add(node)
                                                        node = node.parentFile
                                                    }
                                                    filePathStack = if (base != null && node == base) {
                                                        filePathStack + additions.asReversed()
                                                    } else {
                                                        listOf(file.file)
                                                    }
                                                    currentFile = file.file
                                                } else if (file.uri != null) {
                                                    pathStack = pathStack + file.uri
                                                    currentUri = file.uri
                                                }
                                            } else {
                                                openFileEntry(file)
                                            }
                                        }.padding(horizontal = 12.dp, vertical = 13.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Surface(Modifier.size(44.dp), shape = RoundedCornerShape(13.dp),
                                            color = if (file.isDirectory) MaterialTheme.colorScheme.primary.copy(alpha = 0.13f)
                                            else MaterialTheme.colorScheme.surfaceVariant) {
                                            Box(contentAlignment = Alignment.Center) {
                                                when {
                                                    file.key in selectedKeys -> Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(23.dp))
                                                    isImageFile(file) -> FileThumbnail(file)
                                                    else -> Icon(
                                                        fileIcon(file),
                                                        null,
                                                        tint = if (file.isDirectory) MaterialTheme.colorScheme.primary
                                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(23.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(Modifier.width(13.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(file.name, maxLines = 1, fontWeight = FontWeight.Medium)
                                            Spacer(Modifier.height(3.dp))
                                            Text(
                                                buildString {
                                                    append(if (file.isDirectory) "Folder" else if (file.size < 0L) "File" else formatSize(file.size))
                                                    if (file.modifiedMs > 0L) append(" • ").append(formatModified(file.modifiedMs))
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Box {
                                            IconButton(onClick = { actionTarget = file }) {
                                                Icon(Icons.Default.MoreVert, "Aksi file", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            DropdownMenu(
                                                expanded = actionTarget?.key == file.key,
                                                onDismissRequest = { actionTarget = null }
                                            ) {
                                                DropdownMenuItem(
                                                    text = { Text("Pilih") },
                                                    leadingIcon = { Icon(Icons.Default.CheckCircle, null) },
                                                    onClick = { selectedKeys = selectedKeys + file.key; actionTarget = null }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Salin") },
                                                    leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                                    onClick = {
                                                        clipboardEntry = file
                                                        clipboardParentUri = currentUri
                                                        clipboardIsCut = false
                                                        actionTarget = null
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Potong") },
                                                    leadingIcon = { Icon(Icons.Default.ContentCut, null) },
                                                    onClick = {
                                                        clipboardEntry = file
                                                        clipboardParentUri = currentUri
                                                        clipboardIsCut = true
                                                        actionTarget = null
                                                    }
                                                )
                                                if (file.file != null) {
                                                    if (file.name.endsWith(".zip", ignoreCase = true) && !file.isDirectory) {
                                                        DropdownMenuItem(
                                                            text = { Text("Ekstrak ke folder baru") },
                                                            leadingIcon = { Icon(Icons.Default.Unarchive, null) },
                                                            onClick = {
                                                                actionTarget = null
                                                                val archive = file.file
                                                                val parent = currentFile
                                                                val destination = if (archive != null && parent != null) parent.resolve(archive.nameWithoutExtension) else null
                                                                if (archive != null && destination != null) {
                                                                    runFileOperation({
                                                                        require(!destination.exists()) { "Folder tujuan sudah ada." }
                                                                        require(destination.mkdir()) { "Tidak dapat membuat folder tujuan." }
                                                                        try {
                                                                            extractZipArchive(archive, destination)
                                                                            "OK"
                                                                        } catch (error: Exception) {
                                                                            destination.deleteRecursively()
                                                                            throw error
                                                                        }
                                                                    }, "Arsip diekstrak ke folder baru.")
                                                                }
                                                            }
                                                        )
                                                    } else {
                                                        DropdownMenuItem(
                                                            text = { Text("Kompres ke ZIP") },
                                                            leadingIcon = { Icon(Icons.Default.FolderZip, null) },
                                                            onClick = {
                                                                actionTarget = null
                                                                val source = file.file
                                                                val destination = currentFile?.resolve(file.name + ".zip")
                                                                if (source != null && destination != null) {
                                                                    runFileOperation({
                                                                        createZipArchive(source, destination)
                                                                        "OK"
                                                                    }, "Arsip ZIP berhasil dibuat.")
                                                                }
                                                            }
                                                        )
                                                    }
                                                }
                                                DropdownMenuItem(
                                                    text = { Text("Bagikan") },
                                                    leadingIcon = { Icon(Icons.Default.Share, null) },
                                                    onClick = { actionTarget = null; shareFileEntry(file) }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Ubah nama") },
                                                    leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, null) },
                                                    onClick = {
                                                        dialogName = file.name
                                                        dialogMode = "rename"
                                                    }
                                                )
                                                if (!file.isDirectory && file.name.endsWith(".txt", ignoreCase = true)) {
                                                    DropdownMenuItem(
                                                        text = { Text("Edit teks") },
                                                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                                                        onClick = {
                                                            actionTarget = null
                                                            openTextEditor(file)
                                                        }
                                                    )
                                                }
                                                DropdownMenuItem(
                                                    text = { Text("Hapus") },
                                                    leadingIcon = { Icon(Icons.Default.Delete, null) },
                                                    onClick = { dialogMode = "delete_confirm" }
                                                )
                                            }
                                        }
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                                }
                            }
                        }
                    }
                }
            }

            if (dialogMode.isNotEmpty()) {
                AlertDialog(
                    onDismissRequest = { dialogMode = ""; actionTarget = null },
                    title = {
                        Text(
                            when (dialogMode) {
                                "create_folder" -> "Buat folder"
                                "create_file" -> "Buat file teks"
                                "rename" -> "Ubah nama"
                                "delete_confirm", "bulk_delete_confirm" -> "Hapus item?"
                                "edit_text" -> "Editor teks"
                                else -> "RFiles"
                            },
                            fontWeight = FontWeight.Bold
                        )
                    },
                    text = {
                        when (dialogMode) {
                            "create_folder", "create_file", "rename" -> {
                                OutlinedTextField(
                                    value = dialogName,
                                    onValueChange = { dialogName = it },
                                    singleLine = true,
                                    label = { Text("Nama") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            "delete_confirm" -> Text("Item ini dan seluruh isi foldernya akan dihapus. Tindakan ini tidak dapat dibatalkan.")
                            "bulk_delete_confirm" -> Text("Hapus ${selectedKeys.size} item terpilih beserta seluruh isi foldernya? Tindakan ini tidak dapat dibatalkan.")
                            "edit_text" -> OutlinedTextField(
                                value = editorText,
                                onValueChange = { editorText = it },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 480.dp),
                                label = { Text("Isi file") },
                                minLines = 8
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            when (dialogMode) {
                                "create_folder" -> createItem(true)
                                "create_file" -> createItem(false)
                                "rename" -> renameSelected()
                                "delete_confirm" -> deleteSelected()
                                "bulk_delete_confirm" -> deleteMultipleSelected()
                                "edit_text" -> {
                                    val target = editorTarget
                                    if (target != null) {
                                        val textToSave = editorText
                                        if (textToSave.toByteArray(Charsets.UTF_8).size > maxTextBytes) {
                                            android.widget.Toast.makeText(this@MainActivity, "Teks melebihi batas editor 2 MB.", android.widget.Toast.LENGTH_LONG).show()
                                        } else {
                                            dialogMode = ""
                                            runFileOperation({
                                                if (target.file != null) FileSystemRepository.writeText(target.file.absolutePath, textToSave)
                                                else if (target.uri != null) {
                                                    contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(textToSave.toByteArray(Charsets.UTF_8)) }
                                                        ?: error("Tidak dapat menyimpan file")
                                                    "OK"
                                                } else "ERROR:Target file tidak valid"
                                            }, "Teks disimpan.")
                                        }
                                    } else dialogMode = ""
                                }
                            }
                        }) {
                            Text(if (dialogMode == "delete_confirm" || dialogMode == "bulk_delete_confirm") "Hapus" else if (dialogMode == "edit_text") "Simpan" else "Lanjut")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { dialogMode = ""; actionTarget = null }) { Text("Batal") }
                    },
                    shape = RoundedCornerShape(24.dp)
                )
            }

            if (showPermissionDialog) {
                AlertDialog(
                    onDismissRequest = { showPermissionDialog = false },
                    title = { Text("Izin RFiles", fontWeight = FontWeight.Bold) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.FolderOpen, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Akses semua file", fontWeight = FontWeight.SemiBold)
                                    Text(if (allFilesGranted) "Sudah aktif" else "Diperlukan untuk akses penyimpanan luas",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (!allFilesGranted) TextButton(onClick = { openAllFilesSettings() }) { Text("Aktifkan") }
                            }

                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showPermissionDialog = false }) { Text("Selesai") }
                    },
                    shape = RoundedCornerShape(24.dp)
                )
            }
        }
    }

    private fun fileIcon(entry: FileEntry): androidx.compose.ui.graphics.vector.ImageVector {
        if (entry.isDirectory) return Icons.Default.Folder
        return when (entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "pdf" -> Icons.Default.PictureAsPdf
            "zip", "rar", "7z", "tar", "gz" -> Icons.Default.FolderZip
            "mp3", "m4a", "aac", "wav", "flac", "ogg" -> Icons.Default.MusicNote
            "mp4", "mkv", "mov", "webm", "avi" -> Icons.Default.Movie
            "txt", "md", "log", "csv" -> Icons.Default.Description
            else -> Icons.Default.InsertDriveFile
        }
    }

    @Composable
    private fun QuickAccessCard(
        title: String,
        subtitle: String,
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        modifier: Modifier = Modifier,
        onClick: () -> Unit
    ) {
        Card(
            modifier = modifier.clickable(onClick = onClick),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(Modifier.padding(16.dp)) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(25.dp))
                Spacer(Modifier.height(16.dp))
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    private fun formatModified(timestamp: Long): String =
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            .format(java.util.Date(timestamp))

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
        else -> "${bytes / (1024L * 1024 * 1024)} GB"
    }
}

package com.adib.rfiles

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FileEntry(val name: String, val uri: Uri, val isDirectory: Boolean, val size: Long)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannel()
        setContent { RFilesApp() }
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "rfiles_general",
                "RFiles",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifikasi dari RFiles"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    @Composable
    private fun RFilesApp() {
        var treeUri by remember { mutableStateOf<Uri?>(null) }
        var currentUri by remember { mutableStateOf<Uri?>(null) }
        var pathStack by remember { mutableStateOf(listOf<Uri>()) }
        var entries by remember { mutableStateOf(listOf<FileEntry>()) }
        var visibleEntries by remember { mutableStateOf(listOf<FileEntry>()) }
        var searching by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var allFilesGranted by remember { mutableStateOf(hasAllFilesAccess()) }
        var notificationGranted by remember {
            mutableStateOf(Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        }

        val allFilesSettings = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) {
            allFilesGranted = hasAllFilesAccess()
        }
        val notificationPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            notificationGranted = granted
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

        fun requestNotifications() {
            if (Build.VERSION.SDK_INT >= 33) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                notificationGranted = true
            }
        }

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                treeUri = uri
                currentUri = uri
                pathStack = listOf(uri)
            }
        }

        fun loadFolder(folder: Uri) {
            loading = true
            error = null
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val docId = DocumentsContract.getDocumentId(folder)
                        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, docId)
                        val found = mutableListOf<FileEntry>()
                        contentResolver.query(
                            children,
                            arrayOf(
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE,
                                DocumentsContract.Document.COLUMN_SIZE
                            ),
                            null, null, null
                        )?.use { cursor ->
                            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                            val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                            while (cursor.moveToNext()) {
                                val id = cursor.getString(idCol)
                                val name = cursor.getString(nameCol) ?: "Unnamed"
                                val mime = cursor.getString(mimeCol)
                                val size = if (cursor.isNull(sizeCol)) 0L else cursor.getLong(sizeCol)
                                val uri = DocumentsContract.buildDocumentUriUsingTree(folder, id)
                                found += FileEntry(name, uri, mime == DocumentsContract.Document.MIME_TYPE_DIR, size)
                            }
                        }
                        found
                    }
                }
                result.onSuccess { entries = it }
                    .onFailure { error = it.localizedMessage ?: "Could not read this folder" }
                loading = false
            }
        }

        LaunchedEffect(currentUri) { currentUri?.let { loadFolder(it) } }

        // Debounced search: query providers off the UI thread, then let Rust filter/sort.
        LaunchedEffect(query, treeUri, currentUri, entries) {
            delay(if (query.isBlank()) 0L else 140L)
            searching = query.isNotBlank()
            val term = query.trim()
            val candidates = withContext(Dispatchers.IO) {
                if (term.isBlank()) {
                    entries
                } else {
                    val root = treeUri
                    val providerResults = if (root != null) runCatching {
                        val searchUri = DocumentsContract.buildSearchDocumentsUri(root.authority ?: error("Missing storage authority"), DocumentsContract.getTreeDocumentId(root), term)
                        val found = mutableListOf<FileEntry>()
                        val cursor = contentResolver.query(
                            searchUri,
                            arrayOf(
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE,
                                DocumentsContract.Document.COLUMN_SIZE
                            ),
                            null, null, null
                        ) ?: error("Search is not supported by this storage provider")
                        cursor.use {
                            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                            val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                            while (cursor.moveToNext()) {
                                val id = cursor.getString(idCol)
                                val name = cursor.getString(nameCol) ?: "Unnamed"
                                val mime = cursor.getString(mimeCol)
                                val size = if (cursor.isNull(sizeCol)) 0L else cursor.getLong(sizeCol)
                                found += FileEntry(
                                    name,
                                    DocumentsContract.buildDocumentUriUsingTree(root, id),
                                    mime == DocumentsContract.Document.MIME_TYPE_DIR,
                                    size
                                )
                            }
                        }
                        found
                    }.getOrNull() else null

                    // null means the provider does not support search; empty means no matches.
                    providerResults ?: entries
                }
            }

            val packed = candidates.joinToString("\n") {
                "${if (it.isDirectory) "1" else "0"}\t${it.name.replace("\t", " ").replace("\r", " ").replace("\n", " ")}\t${it.uri}\t${it.size}"
            }
            val sortedText = withContext(Dispatchers.Default) {
                runCatching {
                    RustCore.filterAndSort(packed, term)
                }.getOrDefault("")
            }
            val byUri = candidates.associateBy { it.uri.toString() }
            visibleEntries = sortedText.lineSequence()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    val uriText = line.split('\t', limit = 4).getOrNull(2)
                    byUri[uriText]
                }
                .distinctBy { it.uri }
                .toList()
            searching = false
        }

        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = androidx.compose.ui.graphics.Color(0xFF9AB8FF),
                secondary = androidx.compose.ui.graphics.Color(0xFFB8C7E8),
                background = androidx.compose.ui.graphics.Color(0xFF0B0E14),
                surface = androidx.compose.ui.graphics.Color(0xFF121722)
            )
        ) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 18.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("RFiles", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                            Text("Your files, without the clutter", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { picker.launch(null) }) {
                            Icon(Icons.Default.FolderOpen, contentDescription = "Choose folder")
                        }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (allFilesGranted) Icons.Default.CheckCircle else Icons.Default.FolderOpen,
                                    contentDescription = null,
                                    tint = if (allFilesGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Akses semua file", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (allFilesGranted) "Diizinkan" else "Belum diizinkan",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!allFilesGranted) {
                                    TextButton(onClick = { openAllFilesSettings() }) { Text("Aktifkan") }
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (notificationGranted) Icons.Default.NotificationsActive else Icons.Default.Notifications,
                                    contentDescription = null,
                                    tint = if (notificationGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Notifikasi", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (notificationGranted) "Diizinkan" else "Belum diizinkan",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!notificationGranted) {
                                    TextButton(onClick = { requestNotifications() }) { Text("Izinkan") }
                                }
                            }
                            Text(
                                "Akses semua file dikelola melalui Pengaturan Android. Kamu tetap bisa memilih folder secara manual jika tidak mengaktifkannya.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))

                    OutlinedTextField(
                        value = query, onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Search files and folders") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear")
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp)
                    )
                    Spacer(Modifier.height(16.dp))

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (currentUri == null) "Storage" else "Browse", style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(if (searching) "Searching…" else "${visibleEntries.size} items", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(10.dp))

                    if (currentUri == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(Icons.Default.FolderCopy, null, tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(54.dp))
                                Spacer(Modifier.height(12.dp))
                                Text("Choose a folder to get started", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(6.dp))
                                Text("RFiles uses Android's folder permission system.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.height(18.dp))
                                Button(onClick = { picker.launch(null) }) { Text("Choose folder") }
                            }
                        }
                    } else {
                        if (pathStack.size > 1) {
                            TextButton(onClick = {
                                pathStack = pathStack.dropLast(1)
                                currentUri = pathStack.last()
                            }) { Icon(Icons.Default.ArrowBack, null); Spacer(Modifier.width(6.dp)); Text("Back") }
                        }
                        when {
                            loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                            error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                            else -> {
                                val sorted = visibleEntries
                                if (sorted.isEmpty()) {
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                        Text(if (query.isBlank()) "This folder is empty" else "No matching files")
                                    }
                                } else {
                                    LazyColumn(
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(bottom = 24.dp),
                                        verticalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        items(sorted, key = { it.uri.toString() }) { file ->
                                            Row(
                                                Modifier.fillMaxWidth().clickable {
                                                    if (file.isDirectory) {
                                                        pathStack = pathStack + file.uri
                                                        currentUri = file.uri
                                                    }
                                                }.padding(vertical = 11.dp, horizontal = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    if (file.isDirectory) Icons.Default.Folder else Icons.Default.InsertDriveFile,
                                                    null, tint = if (file.isDirectory) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(27.dp)
                                                )
                                                Spacer(Modifier.width(14.dp))
                                                Column(Modifier.weight(1f)) {
                                                    Text(file.name, maxLines = 1, fontWeight = FontWeight.Medium)
                                                    Text(if (file.isDirectory) "Folder" else formatSize(file.size),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                if (file.isDirectory) Icon(Icons.Default.ChevronRight, null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
        else -> "${bytes / (1024L * 1024 * 1024)} GB"
    }
}

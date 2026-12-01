package com.example.filemanager

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * Android 11/12 me Android/data aur Android/obb ko Android seedhe nahi kholne deta.
 * Raasta: "folder chuno" (SAF) permission. Ek baar permission dene ke baad ye browser unhe padh/likh sakta hai.
 * (Android 13+ par Android ne ye raasta bhi band kar diya hai.)
 */

private const val SAF_AUTH = "com.android.externalstorage.documents"
private const val MAX_OPEN_BYTES = 100L * 1024 * 1024

object SafStore {
    private fun sp(c: Context) = c.getSharedPreferences("saf", Context.MODE_PRIVATE)

    /** Pehle di hui permission (agar ab bhi valid ho) */
    fun get(c: Context, which: String): Uri? {
        val s = sp(c).getString("tree_$which", null) ?: return null
        val uri = Uri.parse(s)
        val ok = c.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        return if (ok) uri else null
    }

    fun put(c: Context, which: String, uri: Uri) {
        sp(c).edit().putString("tree_$which", uri.toString()).apply()
    }
}

class SafEntry(
    val docId: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long
)

private fun docUri(tree: Uri, docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)

private fun listChildren(resolver: ContentResolver, tree: Uri, parentDocId: String): List<SafEntry>? {
    val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
    val cols = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    )
    return try {
        resolver.query(uri, cols, null, null, null)?.use { c ->
            val out = ArrayList<SafEntry>()
            while (c.moveToNext()) {
                val mime = c.getString(2) ?: ""
                out.add(
                    SafEntry(
                        c.getString(0) ?: continue,
                        c.getString(1) ?: "?",
                        mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (c.isNull(3)) 0L else c.getLong(3),
                        if (c.isNull(4)) 0L else c.getLong(4)
                    )
                )
            }
            out.sortedWith(compareBy<SafEntry> { !it.isDir }.thenBy { it.name.lowercase() })
        }
    } catch (e: Exception) {
        null
    }
}

private suspend fun copyStream(ins: InputStream, out: OutputStream, onBytes: (Long) -> Unit) {
    val buf = ByteArray(256 * 1024)
    while (true) {
        val n = ins.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        onBytes(n.toLong())
        currentCoroutineContext().ensureActive()
    }
}

/** Android/data ki file ya folder ko normal storage me copy karta hai */
private suspend fun copyEntryOut(
    resolver: ContentResolver, tree: Uri, e: SafEntry, destDir: File, onBytes: (Long, String) -> Unit
) {
    if (e.isDir) {
        val d = uniqueDir(destDir, e.name)
        d.mkdirs()
        for (c in listChildren(resolver, tree, e.docId) ?: emptyList()) copyEntryOut(resolver, tree, c, d, onBytes)
    } else {
        val out = uniqueFile(destDir, e.name)
        try {
            resolver.openInputStream(docUri(tree, e.docId))?.use { ins ->
                FileOutputStream(out).use { fo -> copyStream(ins, fo) { b -> onBytes(b, e.name) } }
            } ?: error("File khul nahi payi: ${e.name}")
        } catch (ex: Exception) {
            out.delete()
            throw ex
        }
    }
}

private fun queryName(resolver: ContentResolver, uri: Uri): String? =
    try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

/** Phone ki kisi file ko Android/data ke folder me daalta hai */
private suspend fun copyInto(
    resolver: ContentResolver, parent: Uri, src: Uri, onBytes: (Long, String) -> Unit
) {
    val name = queryName(resolver, src) ?: "file"
    val mime = resolver.getType(src) ?: "application/octet-stream"
    val dst = DocumentsContract.createDocument(resolver, parent, mime, name)
        ?: error("File nahi ban payi: $name")
    try {
        resolver.openInputStream(src)?.use { ins ->
            resolver.openOutputStream(dst)?.use { out -> copyStream(ins, out) { b -> onBytes(b, name) } }
                ?: error("Likh nahi paye: $name")
        } ?: error("Padh nahi paye: $name")
    } catch (ex: Exception) {
        try { DocumentsContract.deleteDocument(resolver, dst) } catch (e: Exception) { }
        throw ex
    }
}

class SafBrowserActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        // bade copy ke waqt screen band na ho
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val which = intent.getStringExtra("which") ?: "data"
        val dest = intent.getStringExtra("dest") ?: Environment.getExternalStorageDirectory().absolutePath
        setContent { AppTheme { SafScreen(which, dest) { finish() } } }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SafScreen(which: String, destPath: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val fmt = remember { SimpleDateFormat("yy-MM-dd HH:mm", Locale.getDefault()) }
    val rootId = "primary:Android/$which"

    var tree by remember { mutableStateOf(SafStore.get(context, which)) }
    val stack = remember { mutableStateListOf<Pair<String, String>>() }   // (docId, naam)
    var entries by remember { mutableStateOf<List<SafEntry>?>(null) }
    var loadError by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var progress by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var job by remember { mutableStateOf<Job?>(null) }

    val currentId = stack.lastOrNull()?.first ?: rootId
    fun say(msg: String) { scope.launch { snackbar.showSnackbar(msg) } }

    // ---- permission lena ----
    val grantLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val uri = res.data?.data
        if (uri == null) {
            say("Permission nahi mili")
        } else {
            val id = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { "" }
            if (id != rootId) {
                say("Galat folder chuna. Sirf Android/$which chuno")
            } else {
                try {
                    resolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (e: Exception) { }
                SafStore.put(context, which, uri)
                tree = uri
            }
        }
    }

    fun requestGrant() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(SAF_AUTH, rootId))
        }
        i.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        try { grantLauncher.launch(i) } catch (e: Exception) { say("Folder picker nahi khul paya") }
    }

    // ---- list load ----
    LaunchedEffect(tree, currentId, reload) {
        val t = tree
        if (t != null) {
            entries = null
            loadError = false
            val l = withContext(Dispatchers.IO) { listChildren(resolver, t, currentId) }
            if (l == null) loadError = true
            entries = l ?: emptyList()
        }
    }

    BackHandler(enabled = stack.isNotEmpty() || selected.isNotEmpty() || progress != null) {
        when {
            progress != null -> { job?.cancel(); progress = null }
            selected.isNotEmpty() -> selected = emptySet()
            else -> { stack.removeAt(stack.lastIndex); selected = emptySet() }
        }
    }

    // ---- kaam ----
    var lastTick = 0L
    fun tick(total: Long, name: String) {
        val now = System.currentTimeMillis()
        if (now - lastTick > 250) {
            lastTick = now
            progress = "$name\n${humanSize(total)} ho gaya"
        }
    }

    fun copyOut(items: List<SafEntry>, dest: File) {
        val t = tree ?: return
        job?.cancel()
        progress = "Shuru ho raha hai..."
        job = scope.launch {
            var total = 0L
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    dest.mkdirs()
                    for (e in items) copyEntryOut(resolver, t, e, dest) { b, n -> total += b; tick(total, n) }
                }
            }
            progress = null
            selected = emptySet()
            say(
                r.fold(
                    { "Copy ho gaya (${humanSize(total)}): ${dest.absolutePath}" },
                    { if (it is kotlinx.coroutines.CancellationException) "Copy rok diya" else "Copy nahi hua: ${it.message}" }
                )
            )
        }
    }

    fun copyIn(uris: List<Uri>) {
        val t = tree ?: return
        job?.cancel()
        progress = "Shuru ho raha hai..."
        job = scope.launch {
            var total = 0L
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    for (u in uris) copyInto(resolver, docUri(t, currentId), u) { b, n -> total += b; tick(total, n) }
                }
            }
            progress = null
            reload++
            say(
                r.fold(
                    { "${uris.size} file daal di (${humanSize(total)})" },
                    { if (it is kotlinx.coroutines.CancellationException) "Rok diya" else "Nahi hua: ${it.message}" }
                )
            )
        }
    }

    val addLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) copyIn(uris) }

    fun openEntry(e: SafEntry) {
        val t = tree ?: return
        if (e.size > MAX_OPEN_BYTES) { say("File bahut badi hai (100 MB+). Pehle phone me copy karo"); return }
        progress = "Khol raha hoon...\n${e.name}"
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val f = File(context.cacheDir, "saf/${e.docId.hashCode()}/${e.name}")
                    f.parentFile?.mkdirs()
                    resolver.openInputStream(docUri(t, e.docId))?.use { ins ->
                        FileOutputStream(f).use { fo -> ins.copyTo(fo) }
                    } ?: error("File khul nahi payi")
                    f
                }
            }
            progress = null
            val f = r.getOrNull()
            if (f != null) openFile(context, f) else say("Nahi khul paya: ${r.exceptionOrNull()?.message}")
        }
    }

    val list = entries ?: emptyList()
    val sel = list.filter { it.docId in selected }
    val singleSel = sel.singleOrNull()
    val title = "Android/$which" + if (stack.isNotEmpty()) "/" + stack.joinToString("/") { it.second } else ""

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = {
                        if (stack.isNotEmpty()) { stack.removeAt(stack.lastIndex); selected = emptySet() }
                        else onClose()
                    }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    if (tree != null) {
                        IconButton(onClick = { reload++ }) { Icon(Icons.Default.Refresh, "Refresh") }
                        IconButton(onClick = { dialog = "folder" }) { Icon(Icons.Default.CreateNewFolder, "Naya folder") }
                        IconButton(onClick = { addLauncher.launch(arrayOf("*/*")) }) {
                            Icon(Icons.Default.FileUpload, "Phone se file daalo")
                        }
                    }
                },
                colors = appBarColors()
            )
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            val t = tree
            when {
                t == null -> Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.Lock, null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Text("Android/$which ki permission chahiye", fontSize = 18.sp, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Android is folder ko seedha kholne nahi deta. Neeche button dabao, phir khulne wale " +
                                "folder picker me niche wala \"Use this folder\" (Is folder ka use karo) dabao " +
                                "aur uske baad \"Allow\" (Anumati do) dabao. Ye sirf ek baar karna hai.",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { requestGrant() }) { Text("Permission do") }
                    if (Build.VERSION.SDK_INT >= 33) {
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "Dhyan: aapke phone par Android 13 ya naya hai. Is version par Android ye raasta bhi " +
                                    "band kar deta hai, isliye shayad ye kaam na kare.",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center
                        )
                    } else {
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "Agar \"Use this folder\" button dabta hi nahi ya picker mana kar de, to aapke phone " +
                                    "me ye raasta band hai.",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                entries == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                loadError -> Column(
                    Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Ye folder padh nahi paye. Permission shayad hat gayi hai.", textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { requestGrant() }) { Text("Dobara permission do") }
                }
                list.isEmpty() -> Text(
                    "Folder khaali hai", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center)
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(list, key = { it.docId }) { e ->
                        val isSel = e.docId in selected
                        val appLabel = remember(e.name, stack.size) {
                            if (stack.isEmpty() && e.isDir) {
                                try {
                                    val pm = context.packageManager
                                    pm.getApplicationInfo(e.name, 0).loadLabel(pm).toString()
                                } catch (ex: Exception) { null }
                            } else null
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .background(if (isSel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .combinedClickable(
                                    onClick = {
                                        when {
                                            selected.isNotEmpty() ->
                                                selected = if (isSel) selected - e.docId else selected + e.docId
                                            e.isDir -> { stack.add(e.docId to e.name); selected = emptySet() }
                                            else -> openEntry(e)
                                        }
                                    },
                                    onLongClick = {
                                        selected = selected + e.docId
                                        dialog = "actions"
                                    }
                                )
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FileIcon(File(e.name), 30.dp, e.isDir)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(e.name, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    appLabel ?: if (e.isDir) "Folder"
                                    else humanSize(e.size) + if (e.modified > 0) "   " + fmt.format(Date(e.modified)) else "",
                                    fontSize = 10.sp, color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }

            progress?.let { p ->
                Card(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(p, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        TextButton(onClick = { job?.cancel(); progress = null }) { Text("Rok do") }
                    }
                }
            }
        }
    }

    when (dialog) {
        "actions" -> if (sel.isNotEmpty()) AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(singleSel?.name ?: "${sel.size} items", fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    ActionRow(Icons.Default.ContentCopy, "Phone me copy karo") { dialog = "copy" }
                    ActionRow(
                        Icons.Default.PlayArrow, "Kholo",
                        singleSel != null && !singleSel.isDir
                    ) { dialog = null; singleSel?.let { openEntry(it) } }
                    ActionRow(Icons.Default.Edit, "Rename", singleSel != null) { dialog = "rename" }
                    ActionRow(Icons.Default.Delete, "Delete") { dialog = "delete" }
                }
            },
            confirmButton = { TextButton({ dialog = null }) { Text("Close") } }
        )
        "copy" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Kahan copy karein?") },
            text = {
                Column {
                    ActionRow(Icons.Default.Folder, "Abhi khula folder: ${shortPath(File(destPath))}") {
                        dialog = null; copyOut(sel, File(destPath))
                    }
                    ActionRow(Icons.Default.Archive, "AllInOneFM/copied folder me") {
                        dialog = null
                        copyOut(sel, File(Environment.getExternalStorageDirectory(), "AllInOneFM/copied"))
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } }
        )
        "rename" -> singleSel?.let { e ->
            NameDialog("Rename", e.name, { dialog = null }) { newName ->
                dialog = null
                val t = tree
                if (t != null) scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        try { DocumentsContract.renameDocument(resolver, docUri(t, e.docId), newName) != null }
                        catch (ex: Exception) { false }
                    }
                    selected = emptySet()
                    reload++
                    say(if (ok) "Rename ho gaya" else "Rename nahi hua")
                }
            }
        }
        "folder" -> NameDialog("Naya folder", "", { dialog = null }) { name ->
            dialog = null
            val t = tree
            if (t != null) scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        DocumentsContract.createDocument(
                            resolver, docUri(t, currentId), DocumentsContract.Document.MIME_TYPE_DIR, name
                        ) != null
                    } catch (ex: Exception) { false }
                }
                reload++
                say(if (ok) "Folder ban gaya" else "Folder nahi bana")
            }
        }
        "delete" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Delete karein? (${sel.size})") },
            text = { Text("Ye hamesha ke liye delete honge (Recycle Bin me nahi jayenge). Kisi app ka data delete karne se wo app kharab ho sakta hai.") },
            confirmButton = {
                TextButton({
                    dialog = null
                    val t = tree
                    val ids = sel.map { it.docId }
                    if (t != null) scope.launch {
                        val failed = withContext(Dispatchers.IO) {
                            ids.count { id ->
                                try { !DocumentsContract.deleteDocument(resolver, docUri(t, id)) }
                                catch (ex: Exception) { true }
                            }
                        }
                        selected = emptySet()
                        reload++
                        say(if (failed == 0) "Delete ho gaya" else "$failed delete nahi hue")
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } }
        )
    }
}

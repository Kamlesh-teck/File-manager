package com.example.filemanager

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class StorageActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        val path = intent.getStringExtra("path")
        setContent { AppTheme { StorageScreen(path) { finish() } } }
    }
}

/** Naam + size + (relative) patli bar wali ek row */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SizeRow(
    title: String,
    subtitle: String,
    size: Long,
    fraction: Float,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    onLong: (() -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLong)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            icon()
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    subtitle, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                humanSize(size), fontSize = 13.sp, color = MaterialTheme.colorScheme.primary
            )
        }
        LinearProgressIndicator(
            progress = { fraction.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageScreen(startPath: String?, onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val scopes = remember(startPath) {
        val l = mutableListOf<Pair<String, File>>()
        startPath?.let {
            val f = File(it)
            l.add(("Ye folder: " + f.name.ifEmpty { "/" }) to f)
        }
        locationList(context)
            .filter { it.first.startsWith("Internal") || it.first.startsWith("SD card") }
            .forEach { l.add(it.first to it.second) }
        l.toList()
    }

    var scopeIdx by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var scanner by remember { mutableStateOf<StorageScanner?>(null) }
    var root by remember { mutableStateOf<DirNode?>(null) }
    val stack = remember { mutableStateListOf<DirNode>() }
    var tab by remember { mutableIntStateOf(0) }
    var catView by remember { mutableStateOf<Cat?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var picked by remember { mutableStateOf<BigFile?>(null) }
    var pickedDir by remember { mutableStateOf<DirNode?>(null) }
    var removed by remember { mutableStateOf(setOf<String>()) }
    var tickFiles by remember { mutableLongStateOf(0L) }
    var tickBytes by remember { mutableLongStateOf(0L) }

    fun say(msg: String) { scope.launch { snackbar.showSnackbar(msg) } }

    fun start() {
        job?.cancel()
        val sc = StorageScanner()
        scanner = sc
        root = null
        stack.clear()
        removed = emptySet()
        catView = null
        tickFiles = 0
        tickBytes = 0
        running = true
        val target = scopes[scopeIdx].second
        job = scope.launch {
            try {
                val r = scanStorage(target, sc)
                root = r
                stack.clear()
                stack.add(r)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say("Scan nahi hua: ${e.message}")
            } finally {
                tickFiles = sc.files.get()
                tickBytes = sc.bytes.get()
                running = false
            }
        }
    }

    LaunchedEffect(Unit) { start() }
    LaunchedEffect(running) {
        while (running) {
            scanner?.let { tickFiles = it.files.get(); tickBytes = it.bytes.get() }
            delay(300)
        }
    }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }

    BackHandler(enabled = (tab == 0 && stack.size > 1) || catView != null) {
        if (catView != null) catView = null else stack.removeAt(stack.lastIndex)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Storage Analyzer", fontSize = 17.sp) },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                colors = appBarColors()
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    scopes.forEachIndexed { i, (name, _) ->
                        FilterChip(
                            selected = scopeIdx == i, onClick = { scopeIdx = i },
                            enabled = !running, label = { Text(name) }
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                if (running) OutlinedButton(onClick = { job?.cancel(); running = false }) { Text("Stop") }
                else Button(onClick = { start() }) { Text("Scan") }
            }

            val r = root
            val sc = scanner
            if (running) {
                Text(
                    "Scan ho raha hai...  $tickFiles files, ${humanSize(tickBytes)}",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (r != null) {
                val f = File(r.path)
                Text(
                    "Is scan me: ${humanSize(r.size)} (${r.fileCount} files)   •   Khaali jagah: ${humanSize(f.freeSpace)}",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }

            if (r != null && sc != null) {
                TabRow(selectedTabIndex = tab) {
                    listOf("Folders", "Badi files", "Types").forEachIndexed { i, t ->
                        Tab(selected = tab == i, onClick = { tab = i; catView = null }, text = { Text(t) })
                    }
                }
                when (tab) {
                    0 -> {
                        val node = stack.lastOrNull() ?: r
                        val kids = remember(node) { node.children.sortedByDescending { it.size } }
                        val direct = node.size - node.children.sumOf { it.size }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                node.path, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            if (stack.size > 1) {
                                TextButton(onClick = { stack.removeAt(stack.lastIndex) }) { Text("Upar") }
                            }
                        }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                            items(kids, key = { it.path }) { d ->
                                SizeRow(
                                    title = d.name,
                                    subtitle = "${d.fileCount} files   •   dabane/long-press: folder me dikhao",
                                    size = d.size,
                                    fraction = if (node.size > 0) d.size.toFloat() / node.size else 0f,
                                    icon = { FileIcon(File(d.path), 28.dp, true) },
                                    onClick = { if (d.children.isNotEmpty() || d.fileCount > 0) stack.add(d) },
                                    onLong = { pickedDir = d }
                                )
                            }
                            if (direct > 0) item {
                                SizeRow(
                                    title = "(is folder ki seedhi files)", subtitle = "",
                                    size = direct,
                                    fraction = if (node.size > 0) direct.toFloat() / node.size else 0f,
                                    icon = { FileIcon(File("x.bin"), 28.dp, false) },
                                    onClick = {}
                                )
                            }
                        }
                    }
                    1 -> {
                        val list = remember(sc, running, removed) { sc.topAll().filter { it.path !in removed } }
                        BigFileList(list, list.maxOfOrNull { it.size } ?: 1L, { openFile(context, File(it.path)) }) { picked = it }
                    }
                    else -> {
                        val cv = catView
                        if (cv == null) {
                            val total = r.size.coerceAtLeast(1L)
                            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                                items(Cat.values().sortedByDescending { sc.catSize[it.ordinal].get() }) { c ->
                                    val sz = sc.catSize[c.ordinal].get()
                                    SizeRow(
                                        title = c.label,
                                        subtitle = "${sc.catCount[c.ordinal].get()} files",
                                        size = sz,
                                        fraction = sz.toFloat() / total,
                                        icon = { FileIcon(File("x." + catSample(c)), 28.dp, false) },
                                        onClick = { catView = c }
                                    )
                                }
                            }
                        } else {
                            Text(
                                "${cv.label}: sabse badi files (peeche jaane ke liye back)",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                            val list = remember(cv, removed) { sc.topCat(cv).filter { it.path !in removed } }
                            BigFileList(list, list.maxOfOrNull { it.size } ?: 1L, { openFile(context, File(it.path)) }) { picked = it }
                        }
                    }
                }
            }
        }
    }

    pickedDir?.let { d ->
        AlertDialog(
            onDismissRequest = { pickedDir = null },
            title = { Text(d.name, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    ActionRow(Icons.Default.Folder, "File manager me kholo") {
                        pickedDir = null
                        ShowRequest.dir = File(d.path)
                        onClose()
                    }
                }
            },
            confirmButton = { TextButton({ pickedDir = null }) { Text("Close") } }
        )
    }

    picked?.let { bf ->
        val f = File(bf.path)
        AlertDialog(
            onDismissRequest = { picked = null },
            title = { Text(f.name, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    Text(humanSize(bf.size) + "   " + (f.parent ?: ""), fontSize = 11.sp)
                    Spacer(Modifier.height(8.dp))
                    ActionRow(Icons.Default.PlayArrow, "Kholo") { picked = null; openFile(context, f) }
                    ActionRow(Icons.Default.Folder, "Folder me dikhao") {
                        picked = null
                        ShowRequest.dir = f.parentFile
                        onClose()
                    }
                    ActionRow(Icons.Default.Delete, "Recycle Bin me bhejo") {
                        picked = null
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { moveToTrash(f).isSuccess }
                            if (ok) { removed = removed + bf.path; say("Recycle Bin me gayi (${humanSize(bf.size)} bachi)") }
                            else say("Nahi ja payi")
                        }
                    }
                }
            },
            confirmButton = { TextButton({ picked = null }) { Text("Close") } }
        )
    }
}

private fun catSample(c: Cat): String = when (c) {
    Cat.IMAGES -> "jpg"
    Cat.VIDEOS -> "mp4"
    Cat.AUDIO -> "mp3"
    Cat.DOCS -> "pdf"
    Cat.ARCHIVES -> "zip"
    Cat.APPS -> "apk"
    Cat.OTHER -> "bin"
}

@Composable
private fun ColumnScope.BigFileList(
    list: List<BigFile>,
    maxSize: Long,
    onOpen: (BigFile) -> Unit,
    onLong: (BigFile) -> Unit
) {
    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
        items(list, key = { it.path }) { b ->
            val f = File(b.path)
            SizeRow(
                title = f.name,
                subtitle = f.parent ?: "",
                size = b.size,
                fraction = b.size.toFloat() / maxSize.coerceAtLeast(1L),
                icon = { FileIcon(f, 28.dp, false) },
                onClick = { onOpen(b) },
                onLong = { onLong(b) }
            )
        }
    }
}

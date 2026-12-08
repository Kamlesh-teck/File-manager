package com.example.filemanager

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DupFile(val path: String, val modified: Long)

class DupGroup(val size: Long, val files: List<DupFile>) {
    /** Extra copies me jitni jagah barbaad ho rahi hai */
    val waste: Long get() = size * (files.size - 1)
}

class DupProgress {
    @Volatile var phase: String = ""
    val scanned = AtomicLong()
    val hashedBytes = AtomicLong()
    @Volatile var totalBytes: Long = 0L
}

private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

/** File ke shuru aur ant ke 64 KB ka hash: poori file padhne se pehle sasta filter */
private fun partialHash(f: File, size: Long): String? = try {
    RandomAccessFile(f, "r").use { raf ->
        val md = MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(64 * 1024)
        var n = raf.read(buf)
        if (n > 0) md.update(buf, 0, n)
        if (size > 128 * 1024) {
            raf.seek(size - 64 * 1024)
            n = raf.read(buf)
            if (n > 0) md.update(buf, 0, n)
        }
        hex(md.digest())
    }
} catch (e: Exception) {
    null
}

private fun CoroutineScope.sha1Full(f: File, pg: DupProgress): String? =
    try {
        val md = MessageDigest.getInstance("SHA-1")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                pg.hashedBytes.addAndGet(n.toLong())
                ensureActive()
            }
        }
        hex(md.digest())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

/** Kuch worker coroutine milkar list ke items par kaam karte hain */
private suspend fun <T> runWorkers(items: List<T>, workers: Int, work: CoroutineScope.(T) -> Unit) {
    coroutineScope {
        val idx = AtomicInteger(0)
        val jobs = (1..workers).map {
            async(Dispatchers.IO) {
                while (true) {
                    ensureActive()
                    val i = idx.getAndIncrement()
                    if (i >= items.size) break
                    this.work(items[i])
                }
            }
        }
        for (j in jobs) j.await()
    }
}

/**
 * 3 charan:
 * 1) size ek jaisa ho
 * 2) shuru + ant ke 64 KB ka hash ek jaisa ho
 * 3) poori file ka SHA-1 ek jaisa ho
 * Tabhi do files "duplicate" maani jati hain.
 */
suspend fun findDuplicates(root: File, minSize: Long, hidden: Boolean, pg: DupProgress): List<DupGroup> =
    withContext(Dispatchers.IO) {
        pg.phase = "Files ginti ho rahi hain..."
        val bySize = HashMap<Long, ArrayList<String>>()
        val lock = Any()
        walkFiles(root, hidden) { f, size ->
            pg.scanned.incrementAndGet()
            if (size >= minSize) synchronized(lock) { bySize.getOrPut(size) { ArrayList() }.add(f.path) }
        }

        val items = ArrayList<Pair<String, Long>>()
        for ((size, paths) in bySize) {
            if (paths.size > 1) for (p in paths) items.add(p to size)
        }
        pg.phase = "Pehli jaanch (${items.size} milti-julti files)..."
        val partial = ConcurrentHashMap<String, MutableList<String>>()
        runWorkers(items, 4) { (path, size) ->
            val h = partialHash(File(path), size)
            if (h != null) {
                partial.computeIfAbsent("$size|$h") { Collections.synchronizedList(ArrayList<String>()) }.add(path)
            }
        }

        val second = ArrayList<Pair<String, Long>>()
        for ((key, paths) in partial) {
            if (paths.size > 1) {
                val size = key.substringBefore('|').toLong()
                for (p in paths) second.add(p to size)
            }
        }
        pg.totalBytes = second.sumOf { it.second }
        pg.phase = "Poori jaanch (${second.size} files, ${humanSize(pg.totalBytes)})..."
        val full = ConcurrentHashMap<String, MutableList<String>>()
        runWorkers(second, 3) { (path, size) ->
            val h = sha1Full(File(path), pg)
            if (h != null) {
                full.computeIfAbsent("$size|$h") { Collections.synchronizedList(ArrayList<String>()) }.add(path)
            }
        }

        val out = ArrayList<DupGroup>()
        for ((key, paths) in full) {
            if (paths.size > 1) {
                val size = key.substringBefore('|').toLong()
                val files = paths.map { DupFile(it, File(it).lastModified()) }
                    .sortedWith(compareBy<DupFile> { it.modified }.thenBy { it.path })
                out.add(DupGroup(size, files))
            }
        }
        out.sortedByDescending { it.waste }
    }

class DuplicateActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        val path = intent.getStringExtra("path")
        setContent { AppTheme { DuplicateScreen(path) { finish() } } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DuplicateScreen(startPath: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val fmt = remember { SimpleDateFormat("yy-MM-dd HH:mm", Locale.getDefault()) }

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
    val mins = listOf("100 KB se bade" to 100L * 1024, "1 MB se bade" to 1024L * 1024, "10 MB se bade" to 10L * 1024 * 1024)

    var scopeIdx by remember { mutableIntStateOf(0) }
    var minIdx by remember { mutableIntStateOf(1) }
    var hidden by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var pg by remember { mutableStateOf<DupProgress?>(null) }
    var groups by remember { mutableStateOf<List<DupGroup>?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var tickPhase by remember { mutableStateOf("") }
    var tickScanned by remember { mutableLongStateOf(0L) }
    var tickHashed by remember { mutableLongStateOf(0L) }
    var tickTotal by remember { mutableLongStateOf(0L) }

    fun say(msg: String) { scope.launch { snackbar.showSnackbar(msg) } }

    fun start() {
        job?.cancel()
        val p = DupProgress()
        pg = p
        groups = null
        selected = emptySet()
        running = true
        val target = scopes[scopeIdx].second
        val min = mins[minIdx].second
        val hid = hidden
        job = scope.launch {
            try {
                groups = findDuplicates(target, min, hid, p)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say("Scan nahi hua: ${e.message}")
            } finally {
                running = false
            }
        }
    }

    LaunchedEffect(running) {
        while (running) {
            pg?.let {
                tickPhase = it.phase
                tickScanned = it.scanned.get()
                tickHashed = it.hashedBytes.get()
                tickTotal = it.totalBytes
            }
            delay(300)
        }
    }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }

    val list = groups
    val sizeByPath = remember(list) {
        list?.flatMap { g -> g.files.map { it.path to g.size } }?.toMap() ?: emptyMap()
    }
    val totalWaste = list?.sumOf { it.waste } ?: 0L
    val selectedBytes = selected.sumOf { sizeByPath[it] ?: 0L }

    fun toggle(g: DupGroup, f: DupFile) {
        if (f.path in selected) {
            selected = selected - f.path
        } else {
            val already = g.files.count { it.path in selected }
            if (already + 1 >= g.files.size) {
                say("Kam se kam ek copy rakhni hai")
                return
            }
            selected = selected + f.path
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Duplicate Finder", fontSize = 17.sp) },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                colors = appBarColors()
            )
        },
        bottomBar = {
            if (list != null && list.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (selected.isEmpty()) "Hatane ke liye files chuno"
                            else "${selected.size} files chuni  •  ${humanSize(selectedBytes)} bachega",
                            fontSize = 13.sp, modifier = Modifier.weight(1f)
                        )
                        Button(enabled = selected.isNotEmpty() && !busy, onClick = { confirm = true }) {
                            Text("Recycle Bin")
                        }
                    }
                }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                scopes.forEachIndexed { i, (name, _) ->
                    FilterChip(selected = scopeIdx == i, onClick = { scopeIdx = i }, enabled = !running, label = { Text(name) })
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                mins.forEachIndexed { i, (name, _) ->
                    FilterChip(selected = minIdx == i, onClick = { minIdx = i }, enabled = !running, label = { Text(name) })
                }
                Checkbox(checked = hidden, onCheckedChange = { hidden = it }, enabled = !running)
                Text("Hidden bhi", fontSize = 13.sp)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (running) OutlinedButton(onClick = { job?.cancel(); running = false }) { Text("Stop") }
                else Button(onClick = { start() }) { Text("Duplicate dhundo") }
                if (list != null && list.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        // sabse purani copy rakho, baaki chuno
                        selected = list.flatMap { g -> g.files.drop(1).map { it.path } }.toSet()
                    }) { Text("Purani rakho") }
                    OutlinedButton(onClick = {
                        selected = list.flatMap { g -> g.files.dropLast(1).map { it.path } }.toSet()
                    }) { Text("Nayi rakho") }
                    TextButton(onClick = { selected = emptySet() }) { Text("Clear") }
                }
            }

            if (running) {
                Text(
                    "$tickPhase\n$tickScanned files dekhi" +
                            if (tickTotal > 0) "   •   ${humanSize(tickHashed)} / ${humanSize(tickTotal)} jaanchi" else "",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
                if (tickTotal > 0) LinearProgressIndicator(
                    progress = { (tickHashed.toFloat() / tickTotal).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                ) else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (list != null) {
                Text(
                    if (list.isEmpty()) "Koi duplicate nahi mila"
                    else "${list.size} group mile  •  ${humanSize(totalWaste)} extra copies me ja rahi hai",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            if (list != null && list.isNotEmpty()) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    for (g in list) {
                        item(key = "h" + g.files.first().path) {
                            Text(
                                "${g.files.size} copies  •  ${humanSize(g.size)} har ek  •  ${humanSize(g.waste)} extra",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.fillMaxWidth()
                                    .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)
                            )
                        }
                        items(g.files, key = { it.path }) { f ->
                            val file = File(f.path)
                            Row(
                                Modifier.fillMaxWidth().clickable { toggle(g, f) }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(checked = f.path in selected, onCheckedChange = { toggle(g, f) })
                                FileIcon(file, 28.dp, false)
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text(file.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        (file.parent ?: "") + "   " + fmt.format(Date(f.modified)),
                                        fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Hata dein? (${selected.size})") },
            text = {
                Text("Ye ${selected.size} files Recycle Bin me jayengi (${humanSize(selectedBytes)}). " +
                        "Har group me ek copy bachi rahegi. Wahan se wapas la sakte ho.")
            },
            confirmButton = {
                TextButton({
                    confirm = false
                    val paths = selected.toList()
                    busy = true
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            paths.filter { moveToTrash(File(it)).isSuccess }.toSet()
                        }
                        groups = groups
                            ?.map { g -> DupGroup(g.size, g.files.filter { it.path !in ok }) }
                            ?.filter { it.files.size > 1 }
                        selected = selected - ok
                        busy = false
                        say(
                            "${ok.size} files Recycle Bin me gayi" +
                                    if (ok.size < paths.size) " (${paths.size - ok.size} nahi ja payi)" else ""
                        )
                    }
                }) { Text("Haan, hatao") }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
        )
    }
}

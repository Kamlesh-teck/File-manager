package com.example.filemanager

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Main screen se chuni hui files yahan aati hain (Intent me bahut badi list nahi jati) */
object BatchRequest {
    var files: List<File> = emptyList()
}

class BatchInfo(val file: File, val isDir: Boolean)

data class RenameParams(
    val mode: Int,             // 0 number, 1 dhundo-badlo, 2 prefix/suffix, 3 case
    val pattern: String,
    val start: Int,
    val digits: Int,
    val find: String,
    val replace: String,
    val matchCase: Boolean,
    val regex: Boolean,
    val prefix: String,
    val suffix: String,
    val caseMode: Int,         // 0 chhota, 1 bada, 2 Har Shabd Bada
    val keepExt: Boolean
)

class RenameRow(val info: BatchInfo, val newName: String, val problem: String?) {
    val oldName: String get() = info.file.name
    val changed: Boolean get() = newName != oldName
}

/** "photo.jpg" -> ("photo", ".jpg"). Folder ya ".hidden" jaise naam me extension nahi maana jata */
private fun splitName(info: BatchInfo): Pair<String, String> {
    val n = info.file.name
    if (info.isDir) return n to ""
    val i = n.lastIndexOf('.')
    return if (i > 0) n.substring(0, i) to n.substring(i) else n to ""
}

private fun titleCase(s: String): String {
    val sb = StringBuilder()
    var up = true
    for (c in s) {
        sb.append(if (up) c.uppercaseChar() else c.lowercaseChar())
        up = !c.isLetterOrDigit()
    }
    return sb.toString()
}

private fun transform(base: String, idx: Int, p: RenameParams, rx: Regex?): String = when (p.mode) {
    0 -> p.pattern
        .replace("{n}", (p.start + idx).toString().padStart(p.digits, '0'))
        .replace("{name}", base)
    1 -> when {
        p.find.isEmpty() -> base
        rx != null -> rx.replace(base, p.replace)
        else -> base.replace(p.find, p.replace, ignoreCase = !p.matchCase)
    }
    2 -> p.prefix + base + p.suffix
    else -> when (p.caseMode) {
        0 -> base.lowercase()
        1 -> base.uppercase()
        else -> titleCase(base)
    }
}

/** Har file ka naya naam aur (agar ho to) dikkat nikalta hai. Storage ko nahi chhuta, isliye tez hai. */
fun computeRows(infos: List<BatchInfo>, existing: Map<String, Set<String>>, p: RenameParams): List<RenameRow> {
    var regexError: String? = null
    val rx: Regex? = if (p.mode == 1 && p.regex && p.find.isNotEmpty()) {
        try {
            Regex(p.find, if (p.matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE))
        } catch (e: Exception) {
            regexError = "Regex galat hai"
            null
        }
    } else null

    val names = infos.mapIndexed { idx, info ->
        val (base, ext) = if (p.keepExt) splitName(info) else info.file.name to ""
        val nb = try {
            transform(base, idx, p, rx)
        } catch (e: Exception) {
            regexError = "Badalne ka pattern galat hai"
            base
        }
        nb + ext
    }

    val counts = HashMap<String, Int>()
    infos.forEachIndexed { i, info ->
        val key = (info.file.parent ?: "") + "\u0000" + names[i].lowercase()
        counts[key] = (counts[key] ?: 0) + 1
    }
    val originals = infos.groupBy { it.file.parent ?: "" }
        .mapValues { e -> e.value.map { it.file.name.lowercase() }.toSet() }

    return infos.mapIndexed { i, info ->
        val parent = info.file.parent ?: ""
        val nn = names[i]
        val lower = nn.lowercase()
        val changed = nn != info.file.name
        val problem = when {
            regexError != null -> regexError
            nn.isEmpty() -> "Naam khaali hai"
            nn == "." || nn == ".." -> "Galat naam"
            nn.contains('/') || nn.contains('\u0000') -> "Naam me / nahi ho sakta"
            nn.length > 255 -> "Naam bahut lamba hai"
            (counts[parent + "\u0000" + lower] ?: 0) > 1 -> "Do files ka naam ek ho jayega"
            changed && lower in (existing[parent] ?: emptySet()) &&
                    lower !in (originals[parent] ?: emptySet()) -> "Is naam ki file pehle se hai"
            else -> null
        }
        RenameRow(info, nn, problem)
    }
}

/** Agar koi nayi naam kisi doosri chuni hui file ke purane naam jaisa ho (jaise a<->b), to do charan me rename karna padta hai */
fun needsTwoPhase(rows: List<RenameRow>): Boolean {
    val originals = rows.groupBy { it.info.file.parent ?: "" }
        .mapValues { e -> e.value.map { it.oldName.lowercase() }.toSet() }
    return rows.any { it.changed && it.newName.lowercase() in (originals[it.info.file.parent ?: ""] ?: emptySet()) }
}

/** Rename chalata hai. Jo safal hue unki (purani file, nayi file) list deta hai. Background thread me chalao. */
fun applyRenames(
    pairs: List<Pair<File, String>>,
    twoPhase: Boolean,
    onProgress: (Int) -> Unit
): List<Pair<File, File>> {
    val done = ArrayList<Pair<File, File>>()
    if (!twoPhase) {
        pairs.forEachIndexed { i, (f, n) ->
            val target = File(f.parentFile, n)
            if (f.renameTo(target)) done.add(f to target)
            onProgress(i + 1)
        }
    } else {
        // charan 1: sabko ek asthayi naam do, charan 2: asli naam
        val temps = ArrayList<Triple<File, File, String>>()
        pairs.forEachIndexed { i, (f, n) ->
            val tmp = File(f.parentFile, ".aiofm_tmp_${System.nanoTime()}_$i")
            if (f.renameTo(tmp)) temps.add(Triple(f, tmp, n))
            onProgress(i + 1)
        }
        temps.forEachIndexed { i, (orig, tmp, n) ->
            val target = File(orig.parentFile, n)
            if (tmp.renameTo(target)) done.add(orig to target) else tmp.renameTo(orig)
            onProgress(pairs.size + i + 1)
        }
    }
    return done
}

class BatchRenameActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        val files = BatchRequest.files
        if (files.isEmpty()) { finish(); return }
        setContent { AppTheme { BatchRenameScreen(files) { finish() } } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchRenameScreen(files: List<File>, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var infos by remember { mutableStateOf<List<BatchInfo>?>(null) }
    var existing by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }

    var mode by remember { mutableIntStateOf(0) }
    var pattern by remember { mutableStateOf("File_{n}") }
    var startText by remember { mutableStateOf("1") }
    var digitsText by remember { mutableStateOf("3") }
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var matchCase by remember { mutableStateOf(false) }
    var regex by remember { mutableStateOf(false) }
    var prefix by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("") }
    var caseMode by remember { mutableIntStateOf(0) }
    var keepExt by remember { mutableStateOf(true) }

    var busy by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var doneMsg by remember { mutableStateOf<String?>(null) }
    var undo by remember { mutableStateOf<List<Pair<File, File>>>(emptyList()) }

    LaunchedEffect(files) {
        withContext(Dispatchers.IO) {
            val ex = files.groupBy { it.parent ?: "" }.mapValues { e ->
                (File(e.key).list()?.map { it.lowercase() }?.toSet()) ?: emptySet()
            }
            val list = files.map { BatchInfo(it, it.isDirectory) }
            existing = ex
            infos = list
        }
    }

    val params = RenameParams(
        mode, pattern, startText.toIntOrNull() ?: 1, (digitsText.toIntOrNull() ?: 1).coerceIn(1, 9),
        find, replace, matchCase, regex, prefix, suffix, caseMode, keepExt
    )
    val rows = remember(infos, existing, params) {
        infos?.let { computeRows(it, existing, params) } ?: emptyList()
    }
    val changed = rows.filter { it.changed }
    val problems = rows.count { it.problem != null }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Batch rename (${files.size})", fontSize = 17.sp) },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                colors = appBarColors()
            )
        }
    ) { pad ->
        val msg = doneMsg
        if (msg != null) {
            Column(
                Modifier.padding(pad).fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(msg, fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                if (undo.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        val back = undo.map { (from, to) -> to to from.name }
                        scope.launch {
                            busy = 0 to back.size * 2
                            val r = withContext(Dispatchers.IO) {
                                applyRenames(back, true) { n -> busy = n to back.size * 2 }
                            }
                            busy = null
                            undo = emptyList()
                            doneMsg = "Undo ho gaya: ${r.size} files wapas purane naam par"
                        }
                    }) { Text("Undo (purane naam wapas)") }
                    Spacer(Modifier.height(8.dp))
                }
                Button(onClick = onClose) { Text("Theek hai") }
            }
        } else {
            Column(Modifier.padding(pad).fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("Number", "Dhundo-Badlo", "Prefix/Suffix", "Case").forEachIndexed { i, name ->
                        FilterChip(selected = mode == i, onClick = { mode = i }, label = { Text(name) })
                    }
                }

                Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (mode) {
                        0 -> {
                            OutlinedTextField(
                                pattern, { pattern = it }, singleLine = true,
                                label = { Text("Naam ka pattern") },
                                supportingText = { Text("{n} = number, {name} = purana naam. Jaise: Photo_{n}") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    startText, { startText = it.filter { c -> c.isDigit() }.take(7) },
                                    singleLine = true, label = { Text("Shuru number") },
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    digitsText, { digitsText = it.filter { c -> c.isDigit() }.take(1) },
                                    singleLine = true, label = { Text("Kitne ankon me (001)") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        1 -> {
                            OutlinedTextField(
                                find, { find = it }, singleLine = true, label = { Text("Ye dhundo") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                replace, { replace = it }, singleLine = true, label = { Text("Isse badlo") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(checked = matchCase, onCheckedChange = { matchCase = it })
                                Text("Capital/small ka farak", fontSize = 13.sp)
                                Spacer(Modifier.width(12.dp))
                                Checkbox(checked = regex, onCheckedChange = { regex = it })
                                Text("Regex", fontSize = 13.sp)
                            }
                        }
                        2 -> {
                            OutlinedTextField(
                                prefix, { prefix = it }, singleLine = true, label = { Text("Naam ke pehle jodo") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                suffix, { suffix = it }, singleLine = true, label = { Text("Naam ke baad jodo") },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        else -> Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("abc (chhota)", "ABC (bada)", "Abc Def (har shabd)").forEachIndexed { i, name ->
                                FilterChip(selected = caseMode == i, onClick = { caseMode = i }, label = { Text(name) })
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = keepExt, onCheckedChange = { keepExt = it })
                        Text("Extension (.jpg wagairah) na badlo", fontSize = 13.sp)
                    }
                }

                Text(
                    if (infos == null) "Taiyari ho rahi hai..."
                    else "${changed.size} files ka naam badlega" +
                            if (problems > 0) "   •   $problems me dikkat (lal)" else "",
                    fontSize = 12.sp,
                    color = if (problems > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )

                if (infos == null) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        items(rows, key = { it.info.file.absolutePath }) { r ->
                            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                                Text(
                                    r.oldName, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    if (r.changed) "→ ${r.newName}" else "(badlav nahi)",
                                    fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = when {
                                        r.problem != null -> MaterialTheme.colorScheme.error
                                        r.changed -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                                r.problem?.let {
                                    Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }

                val b = busy
                if (b != null) {
                    LinearProgressIndicator(
                        progress = { if (b.second == 0) 0f else b.first.toFloat() / b.second },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Button(
                    enabled = b == null && infos != null && changed.isNotEmpty() && problems == 0,
                    onClick = {
                        val pairs = changed.map { it.info.file to it.newName }
                        val two = needsTwoPhase(rows)
                        val total = if (two) pairs.size * 2 else pairs.size
                        scope.launch {
                            busy = 0 to total
                            val done = withContext(Dispatchers.IO) {
                                applyRenames(pairs, two) { n -> busy = n to total }
                            }
                            busy = null
                            undo = done
                            doneMsg = "${done.size} / ${pairs.size} files ka naam badal gaya"
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(8.dp)
                ) { Text("Rename karo (${changed.size})") }
            }
        }
    }
}

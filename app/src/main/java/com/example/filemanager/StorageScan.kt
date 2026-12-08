package com.example.filemanager

import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicLong

/** Ek entry ki jaankari ek hi call me (symlink ko follow nahi karte, taaki loop ya double ginti na ho) */
class EntryStat(val isDir: Boolean, val isLink: Boolean, val size: Long)

fun statOf(f: File): EntryStat? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        try {
            val a = Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            return EntryStat(a.isDirectory, a.isSymbolicLink, if (a.isRegularFile) a.size() else 0L)
        } catch (e: Exception) {
            return null
        }
    }
    return EntryStat(f.isDirectory, false, if (f.isFile) f.length() else 0L)
}

enum class Cat(val label: String) {
    IMAGES("Photos"), VIDEOS("Videos"), AUDIO("Audio"), DOCS("Documents"),
    ARCHIVES("Archives"), APPS("Apps (APK, obb)"), OTHER("Other")
}

private val SCAN_DOCS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "rtf", "txt", "csv", "epub", "md")
private val SCAN_ARCHIVES = setOf("zip", "rar", "7z", "tar", "gz", "xz", "bz2", "jar", "iso")

fun catOf(ext: String): Cat = when {
    ext in IMAGE_EXTS || ext == "heic" || ext == "heif" || ext == "dng" -> Cat.IMAGES
    ext in VIDEO_EXTS -> Cat.VIDEOS
    ext in AUDIO_EXTS -> Cat.AUDIO
    ext in SCAN_DOCS -> Cat.DOCS
    ext in SCAN_ARCHIVES -> Cat.ARCHIVES
    ext == "apk" || ext == "xapk" || ext == "apks" || ext == "obb" -> Cat.APPS
    else -> Cat.OTHER
}

class DirNode(val name: String, val path: String) {
    var size = 0L
    var fileCount = 0
    val children = ArrayList<DirNode>()
}

class BigFile(val path: String, val size: Long)

/** Scan ke dauran ginti aur sabse badi files jama karta hai (kai thread se saath me chalta hai) */
class StorageScanner {
    val files = AtomicLong()
    val bytes = AtomicLong()
    val dirs = AtomicLong()
    val catSize = Array(Cat.values().size) { AtomicLong() }
    val catCount = Array(Cat.values().size) { AtomicLong() }

    private val cap = 60
    // heaps[0..Cat.size-1] = category wise, aakhri = sab milakar
    private val heaps = Array(Cat.values().size + 1) { PriorityQueue<BigFile>(11, compareBy<BigFile> { it.size }) }

    fun record(f: File, size: Long) {
        files.incrementAndGet()
        bytes.addAndGet(size)
        val ci = catOf(f.name.substringAfterLast('.', "").lowercase()).ordinal
        catSize[ci].addAndGet(size)
        catCount[ci].incrementAndGet()
        offer(ci, f.path, size)
        offer(heaps.size - 1, f.path, size)
    }

    private fun offer(h: Int, path: String, size: Long) {
        val q = heaps[h]
        synchronized(q) {
            if (q.size < cap) q.add(BigFile(path, size))
            else if (size > q.peek().size) {
                q.poll()
                q.add(BigFile(path, size))
            }
        }
    }

    private fun top(h: Int): List<BigFile> = synchronized(heaps[h]) { heaps[h].sortedByDescending { it.size } }
    fun topAll(): List<BigFile> = top(heaps.size - 1)
    fun topCat(c: Cat): List<BigFile> = top(c.ordinal)
}

private fun CoroutineScope.scanSeq(dir: File, node: DirNode, sc: StorageScanner) {
    ensureActive()
    val kids = dir.listFiles() ?: return
    sc.dirs.incrementAndGet()
    for (k in kids) {
        val st = statOf(k) ?: continue
        if (st.isLink) continue
        if (st.isDir) {
            val child = DirNode(k.name, k.path)
            node.children.add(child)
            scanSeq(k, child, sc)
            node.size += child.size
            node.fileCount += child.fileCount
        } else {
            node.size += st.size
            node.fileCount++
            sc.record(k, st.size)
        }
    }
}

/** Upar ke 2 star ke folders alag-alag coroutine me (tez), uske neeche seedha ek-ek karke */
private suspend fun scanPar(dir: File, node: DirNode, sc: StorageScanner, depth: Int): Unit = coroutineScope {
    ensureActive()
    val kids = dir.listFiles() ?: return@coroutineScope
    sc.dirs.incrementAndGet()
    val pending = ArrayList<Pair<DirNode, Deferred<Unit>>>()
    for (k in kids) {
        val st = statOf(k) ?: continue
        if (st.isLink) continue
        if (st.isDir) {
            val child = DirNode(k.name, k.path)
            node.children.add(child)
            if (depth < 2) {
                pending.add(child to async(Dispatchers.IO) { scanPar(k, child, sc, depth + 1) })
            } else {
                scanSeq(k, child, sc)
                node.size += child.size
                node.fileCount += child.fileCount
            }
        } else {
            node.size += st.size
            node.fileCount++
            sc.record(k, st.size)
        }
    }
    for ((child, d) in pending) {
        d.await()
        node.size += child.size
        node.fileCount += child.fileCount
    }
}

suspend fun scanStorage(root: File, sc: StorageScanner): DirNode = withContext(Dispatchers.IO) {
    val node = DirNode(root.name.ifEmpty { "/" }, root.path)
    scanPar(root, node, sc, 0)
    node
}

// ---------------- sirf files ki list (duplicate finder ke liye) ----------------

private fun CoroutineScope.walkSeq(dir: File, hidden: Boolean, onFile: (File, Long) -> Unit) {
    ensureActive()
    val kids = dir.listFiles() ?: return
    for (k in kids) {
        if (!hidden && k.name.startsWith(".")) continue
        if (k.name.startsWith(".AllInOneFM")) continue
        val st = statOf(k) ?: continue
        if (st.isLink) continue
        if (st.isDir) walkSeq(k, hidden, onFile) else onFile(k, st.size)
    }
}

private suspend fun walkPar(dir: File, hidden: Boolean, depth: Int, onFile: (File, Long) -> Unit): Unit = coroutineScope {
    ensureActive()
    val kids = dir.listFiles() ?: return@coroutineScope
    val subs = ArrayList<Deferred<Unit>>()
    for (k in kids) {
        if (!hidden && k.name.startsWith(".")) continue
        if (k.name.startsWith(".AllInOneFM")) continue
        val st = statOf(k) ?: continue
        if (st.isLink) continue
        if (st.isDir) {
            if (depth < 2) subs.add(async(Dispatchers.IO) { walkPar(k, hidden, depth + 1, onFile) })
            else walkSeq(k, hidden, onFile)
        } else onFile(k, st.size)
    }
    for (d in subs) d.await()
}

/** Folder ki saari files par onFile chalata hai (kai thread se, isliye onFile thread-safe hona chahiye) */
suspend fun walkFiles(root: File, hidden: Boolean, onFile: (File, Long) -> Unit) =
    withContext(Dispatchers.IO) { walkPar(root, hidden, 0, onFile) }

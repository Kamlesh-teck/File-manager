package com.example.filemanager

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

/** files = bani files, failed = fail hui, skipped = link/device jaisi cheezein jo nahi banayi */
class ExtractResult(val files: Int, val failed: Int, val skipped: Int = 0)

/** Kuch zip me naam UTF-8 nahi hote (purane Windows zip); tab Latin-1 se padh lete hain taaki extract ho jaye */
private fun openZip(f: File): ZipFile =
    try { ZipFile(f) } catch (e: Exception) { ZipFile(f, Charsets.ISO_8859_1) }

/**
 * Zip / jar / apk ko destDir me extract karta hai.
 * - uniqueNames = true ho to pehle se maujood file overwrite nahi hoti, naye naam me "(1)" lagta hai
 * - destDir se bahar jane wale raste (zip-slip) chhod diye jate hain
 * - koi ek file fail ho to baaki chalti rehti hain (failed me ginti aati hai)
 * - coroutine cancel hone par ruk jata hai aur adhoori file hata deta hai
 */
suspend fun extractArchive(
    zipFile: File,
    destDir: File,
    uniqueNames: Boolean,
    onProgress: (files: Int, bytesDone: Long, bytesTotal: Long, current: String) -> Unit
): ExtractResult {
    var count = 0
    var failed = 0
    var bytesDone = 0L
    openZip(zipFile).use { zip ->
        var total = 0L
        val first = zip.entries()
        while (first.hasMoreElements()) {
            val e = first.nextElement()
            if (!e.isDirectory && e.size > 0) total += e.size
        }
        destDir.mkdirs()
        val destCanon = destDir.canonicalPath
        val en = zip.entries()
        while (en.hasMoreElements()) {
            currentCoroutineContext().ensureActive()
            val e = en.nextElement()
            var out = File(destDir, e.name)
            val canon = out.canonicalPath
            if (canon != destCanon && !canon.startsWith(destCanon + File.separator)) {
                failed++
                continue
            }
            if (e.isDirectory) {
                out.mkdirs()
                continue
            }
            try {
                out.parentFile?.mkdirs()
                if (uniqueNames && out.exists()) out = uniqueFile(out.parentFile ?: destDir, out.name)
                zip.getInputStream(e).use { ins ->
                    FileOutputStream(out).use { fo ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            fo.write(buf, 0, n)
                            bytesDone += n
                            currentCoroutineContext().ensureActive()
                        }
                    }
                }
                if (e.time > 0) out.setLastModified(e.time)
                count++
            } catch (ex: kotlinx.coroutines.CancellationException) {
                out.delete()
                throw ex
            } catch (ex: Exception) {
                out.delete()
                failed++
            }
            onProgress(count, bytesDone, total, e.name)
        }
    }
    return ExtractResult(count, failed)
}


// =====================================================================
//  tar, tar.gz / tgz aur gz (Android me ye built-in nahi hain, isliye apna reader)
// =====================================================================

/** 0 = extract nahi hota, 1 = zip/jar/apk, 2 = tar, 3 = tar.gz/tgz, 4 = akeli .gz file */
fun archiveKind(f: File): Int {
    val n = f.name.lowercase()
    return when {
        n.endsWith(".tar.gz") || n.endsWith(".tgz") -> 3
        n.endsWith(".tar") -> 2
        n.endsWith(".gz") -> 4
        n.substringAfterLast('.', "") in ZIP_EXTS -> 1
        else -> 0
    }
}

fun isExtractable(f: File): Boolean = archiveKind(f) != 0

/** tar / tar.gz / gz (zip nahi): inpar tap karne par seedha Extract ka sawal aata hai */
fun isTarLike(f: File): Boolean = archiveKind(f) in 2..4

/** "foto.tar.gz" -> "foto" (naye folder ka naam banane ke liye) */
fun archiveBaseName(f: File): String {
    val n = f.name
    val l = n.lowercase()
    for (suf in listOf(".tar.gz", ".tgz", ".tar", ".gz", ".zip", ".jar", ".apk")) {
        if (l.endsWith(suf)) return n.substring(0, n.length - suf.length).ifEmpty { "archive" }
    }
    return f.nameWithoutExtension.ifEmpty { "archive" }
}

/** Compressed file ka kitna hissa padha ja chuka hai (progress ke liye) */
private class CountingInput(private val inner: InputStream) : InputStream() {
    var count = 0L
    override fun read(): Int {
        val b = inner.read()
        if (b >= 0) count++
        return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = inner.read(b, off, len)
        if (n > 0) count += n
        return n
    }
    override fun close() = inner.close()
}

/** buf bharne tak padhta hai. Kitne byte mile wo lautata hai (EOF par kam) */
private fun readBlock(ins: InputStream, buf: ByteArray, len: Int = buf.size): Int {
    var off = 0
    while (off < len) {
        val n = ins.read(buf, off, len - off)
        if (n < 0) break
        off += n
    }
    return off
}

private suspend fun skipBytes(ins: InputStream, count: Long) {
    var left = count
    val scratch = ByteArray(64 * 1024)
    while (left > 0) {
        val n = ins.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
        if (n < 0) throw IOException("Tar adhoora hai")
        left -= n
        currentCoroutineContext().ensureActive()
    }
}

private fun cstr(b: ByteArray, off: Int, len: Int): String {
    var end = off
    while (end < off + len && b[end] != 0.toByte()) end++
    return String(b, off, end - off, Charsets.UTF_8)
}

/** tar ka number: aam taur par octal text, bahut bade size ke liye base-256 */
private fun tarNumber(b: ByteArray, off: Int, len: Int): Long {
    if ((b[off].toInt() and 0x80) != 0) {
        var v = (b[off].toLong() and 0x7F)
        for (i in 1 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }
    var v = 0L
    var i = off
    val end = off + len
    while (i < end && (b[i] == ' '.code.toByte() || b[i] == 0.toByte())) i++
    while (i < end && b[i] >= '0'.code.toByte() && b[i] <= '7'.code.toByte()) {
        v = v * 8 + (b[i] - '0'.code.toByte())
        i++
    }
    return v
}

private fun isZeroBlock(b: ByteArray): Boolean {
    for (x in b) if (x != 0.toByte()) return false
    return true
}

private fun checksumOk(h: ByteArray): Boolean {
    var sum = 0L
    for (i in 0 until 512) {
        sum += if (i in 148..155) 32L else (h[i].toLong() and 0xFF)
    }
    return sum == tarNumber(h, 148, 8)
}

/** pax header ke records ("len key=value\n") padhta hai */
private fun parsePax(data: ByteArray): Map<String, String> {
    val m = HashMap<String, String>()
    var i = 0
    while (i < data.size) {
        var sp = i
        while (sp < data.size && data[sp] != ' '.code.toByte()) sp++
        val len = String(data, i, sp - i, Charsets.UTF_8).toIntOrNull() ?: break
        if (len <= 0 || i + len > data.size) break
        val rec = String(data, sp + 1, i + len - sp - 2, Charsets.UTF_8)
        val eq = rec.indexOf('=')
        if (eq > 0) m[rec.substring(0, eq)] = rec.substring(eq + 1)
        i += len
    }
    return m
}

private suspend fun readSmall(ins: InputStream, size: Long): ByteArray {
    if (size < 0 || size > 1024 * 1024) throw IOException("Tar ka header kharab hai")
    val data = ByteArray(size.toInt())
    if (readBlock(ins, data) < data.size) throw IOException("Tar adhoora hai")
    skipBytes(ins, (512 - size % 512) % 512)
    return data
}

/**
 * tar stream ko destDir me kholta hai. GNU lambe naam, pax header aur bade size sambhalta hai.
 * Symlink, hardlink aur device wali entries nahi banata (skipped me ginta hai), aur destDir se bahar jane
 * wale raste chhod deta hai.
 */
private suspend fun extractTarStream(
    ins: InputStream,
    counter: CountingInput,
    total: Long,
    destDir: File,
    uniqueNames: Boolean,
    onProgress: (files: Int, bytesDone: Long, bytesTotal: Long, current: String) -> Unit
): ExtractResult {
    var count = 0
    var failed = 0
    var skipped = 0
    destDir.mkdirs()
    val destCanon = destDir.canonicalPath
    val hdr = ByteArray(512)
    val buf = ByteArray(128 * 1024)
    var longName: String? = null
    var paxPath: String? = null
    var paxSize = -1L

    while (true) {
        currentCoroutineContext().ensureActive()
        val got = readBlock(ins, hdr)
        if (got == 0) break
        if (got < 512) throw IOException("Tar adhoora hai")
        if (isZeroBlock(hdr)) break
        if (!checksumOk(hdr)) throw IOException("Ye valid tar file nahi hai")

        val type = (hdr[156].toInt() and 0xFF).toChar()
        var size = tarNumber(hdr, 124, 12)
        val ustar = cstr(hdr, 257, 6).startsWith("ustar")
        val prefix = if (ustar) cstr(hdr, 345, 155) else ""
        val rawName = cstr(hdr, 0, 100)
        var name = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName

        when (type) {
            'L' -> {
                val d = readSmall(ins, size)
                longName = cstr(d, 0, d.size)
                continue
            }
            'x' -> {
                val p = parsePax(readSmall(ins, size))
                paxPath = p["path"]
                p["size"]?.toLongOrNull()?.let { paxSize = it }
                continue
            }
            'g', 'K' -> {
                readSmall(ins, size)
                continue
            }
        }

        if (longName != null) name = longName
        if (paxPath != null) name = paxPath
        if (paxSize >= 0) size = paxSize
        longName = null
        paxPath = null
        paxSize = -1L

        val isDir = type == '5' || name.endsWith("/")
        val isFile = type == '0' || type == '\u0000' || type == '7'
        val pad = (512 - size % 512) % 512

        if (!isDir && !isFile) {
            // symlink, hardlink, device wagairah
            if (type != '1' && type != '2') skipBytes(ins, size + pad)
            skipped++
            continue
        }

        val clean = name.trimStart('/')
        var out = File(destDir, clean)
        val canon = out.canonicalPath
        val outside = canon != destCanon && !canon.startsWith(destCanon + File.separator)

        if (isDir) {
            if (outside) failed++ else out.mkdirs()
            continue
        }
        if (outside || clean.isEmpty()) {
            skipBytes(ins, size + pad)
            failed++
            continue
        }

        var fo: OutputStream? = null
        var bad = false
        try {
            out.parentFile?.mkdirs()
            if (uniqueNames && out.exists()) out = uniqueFile(out.parentFile ?: destDir, out.name)
            fo = FileOutputStream(out)
        } catch (e: Exception) {
            bad = true
        }
        try {
            var remaining = size
            while (remaining > 0) {
                val r = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (r < 0) throw IOException("Tar adhoora hai")
                if (!bad) {
                    try { fo!!.write(buf, 0, r) } catch (e: Exception) { bad = true }
                }
                remaining -= r
                currentCoroutineContext().ensureActive()
            }
        } catch (e: Exception) {
            // cancel ya adhoora tar: adhoori file hata kar ruk jao
            try { fo?.close() } catch (x: Exception) { }
            out.delete()
            throw e
        }
        try { fo?.close() } catch (e: Exception) { bad = true }
        if (bad) {
            out.delete()
            failed++
        } else {
            val mt = tarNumber(hdr, 136, 12)
            if (mt > 0) out.setLastModified(mt * 1000)
            count++
        }
        skipBytes(ins, pad)
        onProgress(count, counter.count, total, name)
    }
    return ExtractResult(count, failed, skipped)
}

/** Akeli .gz file (jaise notes.txt.gz) ko kholta hai: naam se .gz hata kar */
private suspend fun extractGzSingle(
    file: File,
    destDir: File,
    uniqueNames: Boolean,
    onProgress: (files: Int, bytesDone: Long, bytesTotal: Long, current: String) -> Unit
): ExtractResult {
    destDir.mkdirs()
    val base = if (file.name.lowercase().endsWith(".gz")) file.name.dropLast(3) else file.name
    var out = File(destDir, base.ifEmpty { "file" })
    if (uniqueNames && out.exists()) out = uniqueFile(destDir, out.name)
    val total = file.length()
    try {
        val counter = CountingInput(FileInputStream(file))
        counter.use { c ->
            GZIPInputStream(c).use { g ->
                FileOutputStream(out).use { fo ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = g.read(buf)
                        if (n < 0) break
                        fo.write(buf, 0, n)
                        onProgress(0, c.count, total, out.name)
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
        }
    } catch (e: Exception) {
        out.delete()
        throw e
    }
    return ExtractResult(1, 0)
}

/** zip, jar, apk, tar, tar.gz, tgz, gz: jo bhi ho, sahi tareeke se extract karta hai */
suspend fun extractAny(
    f: File,
    destDir: File,
    uniqueNames: Boolean,
    onProgress: (files: Int, bytesDone: Long, bytesTotal: Long, current: String) -> Unit
): ExtractResult = when (archiveKind(f)) {
    1 -> extractArchive(f, destDir, uniqueNames, onProgress)
    2, 3 -> {
        val counter = CountingInput(FileInputStream(f))
        counter.use { c ->
            val stream: InputStream = if (archiveKind(f) == 3) GZIPInputStream(c, 64 * 1024) else c
            extractTarStream(stream, c, f.length(), destDir, uniqueNames, onProgress)
        }
    }
    4 -> extractGzSingle(f, destDir, uniqueNames, onProgress)
    else -> throw IOException("Ye format extract nahi hota: ${f.name}")
}

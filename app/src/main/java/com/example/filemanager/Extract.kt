package com.example.filemanager

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

class ExtractResult(val files: Int, val failed: Int)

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

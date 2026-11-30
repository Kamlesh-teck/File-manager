package com.example.filemanager

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** Ye extension text maane jate hain: tap karne par apne text editor me khulte hain */
val TEXT_EXTS = setOf(
    "txt", "md", "log", "json", "xml", "html", "htm", "css", "js", "ts", "jsx", "tsx", "kt", "kts",
    "java", "py", "c", "cpp", "h", "hpp", "cs", "go", "rs", "swift", "dart", "php", "sh", "bat",
    "gradle", "yml", "yaml", "toml", "ini", "conf", "cfg", "properties", "csv", "tsv", "sql",
    "smali", "rb", "lua", "pl", "gitignore", "env", "srt", "vtt", "lrc", "svg", "tex", "rtf"
)

/** Doosre apps ko file dene ke liye content:// address (FileProvider se) */
fun uriFor(context: Context, file: File): Uri =
    FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)

fun mimeOf(file: File): String {
    val ext = file.extension.lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        ?: if (ext in TEXT_EXTS) "text/plain" else "*/*"
}

private fun toast(context: Context, msg: String) =
    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

/** "Open with": phone ke jo bhi apps is file ko khol sakte hain unki list dikhata hai */
fun openWith(context: Context, file: File) {
    try {
        val uri = uriFor(context, file)
        val grant = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeOf(file))
            .addFlags(grant)
        view.clipData = ClipData.newRawUri(file.name, uri)
        context.startActivity(Intent.createChooser(view, "Open with").addFlags(grant))
    } catch (e: ActivityNotFoundException) {
        toast(context, "Is file ko kholne wala koi app nahi mila")
    } catch (e: Exception) {
        toast(context, "Nahi khul paya: ${e.message}")
    }
}

private fun commonMime(files: List<File>): String {
    val types = files.map { mimeOf(it) }
    if (types.distinct().size == 1) return types[0]
    val tops = types.map { it.substringBefore('/') }.distinct()
    return if (tops.size == 1) tops[0] + "/*" else "*/*"
}

/** Share: WhatsApp, Bluetooth, email, Drive wagairah ki list dikhata hai */
fun shareFiles(context: Context, files: List<File>) {
    if (files.isEmpty()) return
    try {
        val uris = ArrayList(files.map { uriFor(context, it) })
        val intent = if (files.size == 1) {
            Intent(Intent.ACTION_SEND)
                .setType(mimeOf(files[0]))
                .putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType(commonMime(files))
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = ClipData.newRawUri("files", uris[0])
        for (u in uris.drop(1)) clip.addItem(ClipData.Item(u))
        intent.clipData = clip
        context.startActivity(
            Intent.createChooser(intent, "Share").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    } catch (e: ActivityNotFoundException) {
        toast(context, "Share karne wala koi app nahi mila")
    } catch (e: Exception) {
        toast(context, "Share nahi ho paya: ${e.message}")
    }
}

/**
 * Share se pehle taiyari: folder seedha bheja nahi ja sakta, isliye uska zip bana kar (cache me) bhejte hain.
 * Files jaisi hain waisi hi jati hain. Background thread me chalana.
 */
fun prepareShare(context: Context, items: List<File>): List<File> {
    val dir = File(context.cacheDir, "share")
    dir.deleteRecursively()
    dir.mkdirs()
    return items.map { f ->
        if (f.isDirectory) {
            val z = File(dir, f.name + ".zip")
            createZip(listOf(f), z)
            z
        } else f
    }
}

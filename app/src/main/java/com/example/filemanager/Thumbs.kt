package com.example.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/**
 * Photo, video aur APK ke chhote preview.
 * - sirf wahi rows banati hain jo screen par dikh rahi hain (scroll karke hat jayein to kaam ruk jata hai)
 * - ek saath sirf 3 banate hain, taaki phone na atke
 * - bane hue preview memory cache me rehte hain
 */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 16).toInt().coerceAtLeast(4 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val failed = Collections.synchronizedSet(HashSet<String>())
    private val gate = Semaphore(3)

    const val NONE = 0
    const val IMAGE = 1
    const val VIDEO = 2
    const val APK = 3

    fun kindOf(f: FileItem): Int = when {
        f.isDir -> NONE
        f.ext in IMAGE_EXTS -> IMAGE
        f.ext in VIDEO_EXTS -> VIDEO
        f.ext == "apk" -> APK
        else -> NONE
    }

    fun key(f: FileItem, px: Int) = f.path + "|" + f.modified + "|" + px

    fun cached(key: String): Bitmap? = cache.get(key)

    suspend fun load(ctx: Context, f: FileItem, kind: Int, px: Int): Bitmap? {
        val k = key(f, px)
        cache.get(k)?.let { return it }
        if (k in failed) return null
        return gate.withPermit {
            val hit = cache.get(k)
            if (hit != null) hit
            else {
                val b = withContext(Dispatchers.IO) {
                    try {
                        when (kind) {
                            IMAGE -> imageThumb(f.file, px)
                            VIDEO -> videoThumb(f.file, px)
                            APK -> apkThumb(ctx, f.file, px)
                            else -> null
                        }
                    } catch (e: Exception) {
                        null
                    } catch (e: OutOfMemoryError) {
                        null
                    }
                }
                if (b != null) cache.put(k, b) else failed.add(k)
                b
            }
        }
    }

    private fun imageThumb(file: File, px: Int): Bitmap? {
        val bmp = decodeSampled(file, px * 2) ?: return null
        return ThumbnailUtils.extractThumbnail(bmp, px, px, ThumbnailUtils.OPTIONS_RECYCLE_INPUT)
    }

    private fun videoThumb(file: File, px: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return ThumbnailUtils.createVideoThumbnail(file, Size(px, px), null)
            } catch (e: Exception) {
            }
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            val frame = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            return ThumbnailUtils.extractThumbnail(frame, px, px, ThumbnailUtils.OPTIONS_RECYCLE_INPUT)
        } catch (e: Exception) {
            return null
        } finally {
            try { r.release() } catch (e: Exception) { }
        }
    }

    @Suppress("DEPRECATION")
    private fun apkThumb(ctx: Context, file: File, px: Int): Bitmap? {
        val pm = ctx.packageManager
        val pi = pm.getPackageArchiveInfo(file.absolutePath, 0) ?: return null
        val ai = pi.applicationInfo ?: return null
        ai.sourceDir = file.absolutePath
        ai.publicSourceDir = file.absolutePath
        return drawableToBitmap(ai.loadIcon(pm), px)
    }
}

/** List ki row ka icon: photo/video/APK ho to uska preview, warna rang-birangi icon */
@Composable
fun FileThumb(item: FileItem, size: Dp) {
    val kind = remember(item) { Thumbs.kindOf(item) }
    if (kind == Thumbs.NONE || !Prefs.thumbnails) {
        FileIcon(item.file, size, item.isDir)
    } else {
        val ctx = LocalContext.current.applicationContext
        val raw = with(LocalDensity.current) { size.roundToPx() }
        val px = if (raw <= 96) 96 else 160
        val key = Thumbs.key(item, px)
        var bmp by remember(key) { mutableStateOf(Thumbs.cached(key)) }
        LaunchedEffect(key) {
            if (bmp == null) bmp = Thumbs.load(ctx, item, kind, px)
        }
        val b = bmp
        if (b == null) {
            FileIcon(item.file, size, false)
        } else {
            Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.25f))) {
                Image(
                    bitmap = b.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

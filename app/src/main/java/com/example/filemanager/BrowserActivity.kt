package com.example.filemanager

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Ye files browser me khulti hain (tap karne par) */
val HTML_EXTS = setOf("html", "htm", "xhtml", "mhtml", "mht")

private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

/** Browser ke bookmarks aur search engine ki setting */
object BrowserStore {
    var engine by mutableIntStateOf(0)   // 0 Google, 1 DuckDuckGo, 2 Bing
    val bookmarks = mutableStateListOf<Pair<String, String>>()   // (title, url)
    private var loaded = false

    private fun sp(c: Context) = c.getSharedPreferences("browser", Context.MODE_PRIVATE)

    fun load(c: Context) {
        if (loaded) return
        val s = sp(c)
        engine = s.getInt("engine", 0).coerceIn(0, 2)
        bookmarks.clear()
        s.getString("bookmarks", "")?.split("\n")?.forEach { line ->
            val i = line.indexOf('\t')
            if (i > 0) bookmarks.add(line.substring(0, i) to line.substring(i + 1))
        }
        loaded = true
    }

    private fun save(c: Context) {
        sp(c).edit()
            .putInt("engine", engine)
            .putString("bookmarks", bookmarks.joinToString("\n") { it.first + "\t" + it.second })
            .apply()
    }

    fun setEngine(c: Context, i: Int) { engine = i; save(c) }

    fun isBookmarked(url: String) = bookmarks.any { it.second == url }

    /** Bookmark add ya hata deta hai. Add hua to true */
    fun toggle(c: Context, title: String, url: String): Boolean {
        val idx = bookmarks.indexOfFirst { it.second == url }
        return if (idx >= 0) {
            bookmarks.removeAt(idx); save(c); false
        } else {
            val t = title.replace('\t', ' ').replace('\n', ' ').ifBlank { url }
            bookmarks.add(0, t to url); save(c); true
        }
    }

    fun remove(c: Context, url: String) {
        bookmarks.removeAll { it.second == url }
        save(c)
    }

    fun searchUrl(q: String): String {
        val e = Uri.encode(q)
        return when (engine) {
            1 -> "https://duckduckgo.com/?q=$e"
            2 -> "https://www.bing.com/search?q=$e"
            else -> "https://www.google.com/search?q=$e"
        }
    }

    val homeUrl: String
        get() = when (engine) {
            1 -> "https://duckduckgo.com"
            2 -> "https://www.bing.com"
            else -> "https://www.google.com"
        }
}

private val IP_LIKE = Regex("""^(\d{1,3}\.){3}\d{1,3}(:\d+)?(/.*)?$""")

/** Address bar me jo likha ho use sahi URL banata hai: link, file ka path, ya search */
fun toBrowserUrl(input: String): String {
    val t = input.trim()
    if (t.isEmpty()) return BrowserStore.homeUrl
    val l = t.lowercase()
    return when {
        l.startsWith("http://") || l.startsWith("https://") || l.startsWith("file://") ||
                l.startsWith("about:") || l.startsWith("data:") -> t
        t.startsWith("/") -> Uri.fromFile(File(t)).toString()
        IP_LIKE.matches(t) || l.startsWith("localhost") -> "http://$t"
        !t.contains(' ') && t.contains('.') && !t.endsWith(".") -> "https://$t"
        else -> BrowserStore.searchUrl(t)
    }
}

/** Page ka asli source (HTML) laata hai. file ya http/https ke liye; nahi mila to null */
private fun fetchSource(url: String, ua: String, cookie: String?): String? = try {
    val u = Uri.parse(url)
    when (u.scheme) {
        "file" -> File(u.path ?: "").takeIf { it.isFile && it.length() < 5_000_000 }?.readText()
        "http", "https" -> {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", ua)
            if (!cookie.isNullOrEmpty()) c.setRequestProperty("Cookie", cookie)
            c.inputStream.bufferedReader().use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < 5_000_000) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
        }
        else -> null
    }
} catch (e: Exception) {
    null
}

class WebHolder {
    var view: WebView? = null
    var mobileUa: String = ""
}

class FullHolder {
    var view: View? = null
    var cb: WebChromeClient.CustomViewCallback? = null
}

class DownloadReq(val url: String, val ua: String, val name: String, val mime: String?, val size: Long)

@SuppressLint("SetJavaScriptEnabled")
private fun configure(w: WebView) {
    val s = w.settings
    s.javaScriptEnabled = true
    s.domStorageEnabled = true
    s.allowFileAccess = true          // local HTML ke saath ki images, css, js khulne ke liye
    s.allowContentAccess = true
    s.useWideViewPort = true
    s.loadWithOverviewMode = true
    s.setSupportZoom(true)
    s.builtInZoomControls = true
    s.displayZoomControls = false
    s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    s.javaScriptCanOpenWindowsAutomatically = false
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
}

class BrowserActivity : ComponentActivity() {
    private var web: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        BrowserStore.load(this)
        val path = intent.getStringExtra("path")
        val start = intent.getStringExtra("url")
            ?: path?.let { Uri.fromFile(File(it)).toString() }
            ?: BrowserStore.homeUrl
        setContent { AppTheme { BrowserScreen(start, onWebView = { web = it }) { finish() } } }
    }

    override fun onPause() {
        web?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(startUrl: String, onWebView: (WebView?) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = context as Activity
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val focusManager = LocalFocusManager.current
    val holder = remember { WebHolder() }
    val full = remember { FullHolder() }
    val chooserCb = remember { arrayOfNulls<ValueCallback<Array<Uri>>>(1) }

    var pageUrl by remember { mutableStateOf(startUrl) }
    var pageTitle by remember { mutableStateOf("") }
    var field by remember { mutableStateOf(TextFieldValue(startUrl)) }
    var focused by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var canBack by remember { mutableStateOf(false) }
    var canFwd by remember { mutableStateOf(false) }
    var desktop by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var findOpen by remember { mutableStateOf(false) }
    var findText by remember { mutableStateOf("") }
    var isFull by remember { mutableStateOf(false) }
    var dl by remember { mutableStateOf<DownloadReq?>(null) }

    fun say(msg: String) { scope.launch { snackbar.showSnackbar(msg) } }

    fun go(input: String) {
        focusManager.clearFocus()
        holder.view?.loadUrl(toBrowserUrl(input))
    }

    fun setBars(hide: Boolean) {
        val c = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (hide) {
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun exitFull() {
        val v = full.view ?: return
        (activity.window.decorView as ViewGroup).removeView(v)
        full.cb?.onCustomViewHidden()
        full.view = null
        full.cb = null
        isFull = false
        setBars(false)
    }

    val chooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        chooserCb[0]?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
        chooserCb[0] = null
    }

    fun startDownload(r: DownloadReq) {
        try {
            val req = DownloadManager.Request(Uri.parse(r.url))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, r.name)
            if (!r.mime.isNullOrBlank()) req.setMimeType(r.mime)
            req.addRequestHeader("User-Agent", r.ua)
            CookieManager.getInstance().getCookie(r.url)?.let { req.addRequestHeader("Cookie", it) }
            (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            say("Download shuru: ${r.name} (Download folder me aayegi)")
        } catch (e: Exception) {
            say("Download nahi hua: ${e.message}")
        }
    }

    fun openSource(text: String?) {
        if (text == null) { say("Source nahi mila"); return }
        val f = File(context.cacheDir, "source/page.html")
        f.parentFile?.mkdirs()
        f.writeText(text)
        context.startActivity(Intent(context, EditorActivity::class.java).putExtra("path", f.absolutePath))
    }

    fun viewSource() {
        val w = holder.view ?: return
        val url = w.url ?: return
        val ua = w.settings.userAgentString
        val cookie = CookieManager.getInstance().getCookie(url)
        scope.launch {
            val raw = withContext(Dispatchers.IO) { fetchSource(url, ua, cookie) }
            if (raw != null) openSource(raw)
            else {
                // seedha source nahi mila (login wala page ho sakta hai): page ka DOM dikhao
                w.evaluateJavascript("(function(){return document.documentElement.outerHTML})()") { r ->
                    val s = try { org.json.JSONTokener(r).nextValue() as? String } catch (e: Exception) { null }
                    openSource(s)
                }
            }
        }
    }

    fun savePage() {
        val w = holder.view ?: return
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        val name = pageTitle.ifBlank { "page" }.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(60) + ".mht"
        val f = uniqueFile(dir, name)
        w.saveWebArchive(f.absolutePath, false) { p ->
            say(if (p != null) "Page save ho gaya: ${f.name}" else "Page save nahi hua")
        }
    }

    fun setDesktop(on: Boolean) {
        val w = holder.view ?: return
        desktop = on
        w.settings.userAgentString = if (on) DESKTOP_UA else holder.mobileUa
        w.reload()
    }

    LaunchedEffect(pageUrl, focused) { if (!focused) field = TextFieldValue(pageUrl) }

    DisposableEffect(Unit) {
        onDispose {
            if (full.view != null) exitFull()
            onWebView(null)
        }
    }

    BackHandler(enabled = isFull || findOpen || canBack) {
        when {
            isFull -> exitFull()
            findOpen -> { findOpen = false; holder.view?.clearMatches() }
            else -> holder.view?.goBack()
        }
    }

    val bookmarked = BrowserStore.isBookmarked(pageUrl)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (!isFull) Column {
                TopAppBar(
                    title = {
                        Box(
                            Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(20.dp))
                                .background(Color.White.copy(alpha = 0.22f)).padding(horizontal = 14.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            BasicTextField(
                                value = field,
                                onValueChange = { field = it },
                                singleLine = true,
                                textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                                cursorBrush = SolidColor(Color.White),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                                keyboardActions = KeyboardActions(onGo = { go(field.text) }),
                                modifier = Modifier.fillMaxWidth().onFocusChanged {
                                    focused = it.isFocused
                                    if (it.isFocused) field = field.copy(selection = TextRange(0, field.text.length))
                                }
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Band karo") }
                    },
                    actions = {
                        IconButton(onClick = { if (loading) holder.view?.stopLoading() else holder.view?.reload() }) {
                            Icon(if (loading) Icons.Default.Close else Icons.Default.Refresh, "Reload")
                        }
                    },
                    colors = appBarColors()
                )
                if (loading) LinearProgressIndicator(
                    progress = { progress / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp)
                )
                if (findOpen) Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = findText,
                            onValueChange = { findText = it; holder.view?.findAllAsync(it) },
                            singleLine = true, placeholder = { Text("Page me dhundo") },
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { holder.view?.findNext(false) }) { Icon(Icons.Default.KeyboardArrowUp, "Pichla") }
                        IconButton(onClick = { holder.view?.findNext(true) }) { Icon(Icons.Default.KeyboardArrowDown, "Agla") }
                        IconButton(onClick = { findOpen = false; holder.view?.clearMatches() }) { Icon(Icons.Default.Close, "Band") }
                    }
                }
            }
        },
        bottomBar = {
            if (!isFull) Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().height(48.dp),
                    horizontalArrangement = Arrangement.SpaceAround,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { holder.view?.goBack() }, enabled = canBack) {
                        Icon(Icons.Default.ArrowBack, "Peeche")
                    }
                    IconButton(onClick = { holder.view?.goForward() }, enabled = canFwd) {
                        Icon(Icons.Default.ArrowForward, "Aage")
                    }
                    IconButton(onClick = { go(BrowserStore.homeUrl) }) { Icon(Icons.Default.Home, "Home") }
                    IconButton(onClick = {
                        val added = BrowserStore.toggle(context, pageTitle, pageUrl)
                        say(if (added) "Bookmark ban gaya" else "Bookmark hata diya")
                    }) {
                        Icon(
                            if (bookmarked) Icons.Default.Star else Icons.Default.StarBorder, "Bookmark",
                            tint = if (bookmarked) MaterialTheme.colorScheme.primary else LocalContentColor.current
                        )
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, "Menu") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Bookmarks") },
                                leadingIcon = { Icon(Icons.Default.Bookmark, null) },
                                onClick = { menuOpen = false; dialog = "bookmarks" }
                            )
                            DropdownMenuItem(
                                text = { Text("Desktop site") },
                                trailingIcon = { Checkbox(checked = desktop, onCheckedChange = null) },
                                onClick = { menuOpen = false; setDesktop(!desktop) }
                            )
                            DropdownMenuItem(
                                text = { Text("Page me dhundo") },
                                leadingIcon = { Icon(Icons.Default.Search, null) },
                                onClick = { menuOpen = false; findOpen = true }
                            )
                            DropdownMenuItem(
                                text = { Text("Source dekho / edit") },
                                leadingIcon = { Icon(Icons.Default.Code, null) },
                                onClick = { menuOpen = false; viewSource() }
                            )
                            DropdownMenuItem(
                                text = { Text("Page save karo (.mht)") },
                                leadingIcon = { Icon(Icons.Default.Archive, null) },
                                onClick = { menuOpen = false; savePage() }
                            )
                            DropdownMenuItem(
                                text = { Text("Link share karo") },
                                leadingIcon = { Icon(Icons.Default.Share, null) },
                                onClick = {
                                    menuOpen = false
                                    val i = Intent(Intent.ACTION_SEND).setType("text/plain")
                                        .putExtra(Intent.EXTRA_TEXT, pageUrl)
                                    context.startActivity(Intent.createChooser(i, "Share"))
                                }
                            )
                            if (pageUrl.startsWith("http")) DropdownMenuItem(
                                text = { Text("Dusre browser me kholo") },
                                leadingIcon = { Icon(Icons.Default.Language, null) },
                                onClick = {
                                    menuOpen = false
                                    try {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pageUrl)))
                                    } catch (e: Exception) { say("Koi browser nahi mila") }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Downloads folder dekho") },
                                leadingIcon = { Icon(Icons.Default.Folder, null) },
                                onClick = {
                                    menuOpen = false
                                    ShowRequest.dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                                    onClose()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Search engine") },
                                leadingIcon = { Icon(Icons.Default.Settings, null) },
                                onClick = { menuOpen = false; dialog = "engine" }
                            )
                            DropdownMenuItem(
                                text = { Text("History/cookies saaf karo") },
                                leadingIcon = { Icon(Icons.Default.Delete, null) },
                                onClick = { menuOpen = false; dialog = "clear" }
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        AndroidView(
            modifier = Modifier.padding(if (isFull) PaddingValues(0.dp) else pad).fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    configure(this)
                    holder.view = this
                    holder.mobileUa = settings.userAgentString
                    onWebView(this)

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            loading = true
                            if (url != null) pageUrl = url
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            loading = false
                            pageTitle = view?.title ?: ""
                            canBack = view?.canGoBack() ?: false
                            canFwd = view?.canGoForward() ?: false
                        }

                        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                            if (url != null) pageUrl = url
                            canBack = view?.canGoBack() ?: false
                            canFwd = view?.canGoForward() ?: false
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url ?: return false
                            val scheme = u.scheme?.lowercase() ?: return false
                            if (scheme in setOf("http", "https", "file", "about", "data", "javascript", "blob")) return false
                            // mail, phone, map, play store jaise links doosre app me; baaki sab band
                            if (scheme in setOf("mailto", "tel", "sms", "geo", "market")) {
                                try { activity.startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { }
                            }
                            return true
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            Toast.makeText(activity, "Page crash ho gaya, browser band ho raha hai", Toast.LENGTH_LONG).show()
                            onClose()
                            return true
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                        }

                        override fun onReceivedTitle(view: WebView?, title: String?) {
                            pageTitle = title ?: ""
                        }

                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            chooserCb[0]?.onReceiveValue(null)
                            chooserCb[0] = filePathCallback
                            return try {
                                chooserLauncher.launch(fileChooserParams!!.createIntent())
                                true
                            } catch (e: Exception) {
                                chooserCb[0] = null
                                false
                            }
                        }

                        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                            if (view == null) return
                            if (full.view != null) { callback?.onCustomViewHidden(); return }
                            full.view = view
                            full.cb = callback
                            (activity.window.decorView as ViewGroup).addView(
                                view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            )
                            isFull = true
                            setBars(true)
                        }

                        override fun onHideCustomView() {
                            exitFull()
                        }

                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            android.app.AlertDialog.Builder(activity)
                                .setMessage(message)
                                .setPositiveButton("OK") { _, _ -> result?.confirm() }
                                .setOnCancelListener { result?.cancel() }
                                .show()
                            return true
                        }

                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            android.app.AlertDialog.Builder(activity)
                                .setMessage(message)
                                .setPositiveButton("OK") { _, _ -> result?.confirm() }
                                .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                                .setOnCancelListener { result?.cancel() }
                                .show()
                            return true
                        }
                    }

                    setDownloadListener { url, ua, cd, mime, len ->
                        if (url.startsWith("blob:") || url.startsWith("data:")) {
                            say("Is tarah ka download (blob/data) abhi support nahi hai")
                        } else {
                            dl = DownloadReq(url, ua ?: "", URLUtil.guessFileName(url, cd, mime), mime, len)
                        }
                    }

                    loadUrl(startUrl)
                }
            },
            onRelease = { w ->
                w.stopLoading()
                w.destroy()
            }
        )
    }

    when (dialog) {
        "bookmarks" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Bookmarks") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (BrowserStore.bookmarks.isEmpty()) {
                        Text("Koi bookmark nahi. Neeche ke star se page jodo.", fontSize = 13.sp)
                    }
                    for ((title, url) in BrowserStore.bookmarks.toList()) {
                        Row(
                            Modifier.fillMaxWidth().clickable { dialog = null; go(url) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    url, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { BrowserStore.remove(context, url) }) {
                                Icon(Icons.Default.Close, "Hatao")
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton({ dialog = null }) { Text("Close") } }
        )
        "engine" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Search engine") },
            text = {
                Column {
                    listOf("Google", "DuckDuckGo", "Bing").forEachIndexed { i, name ->
                        Row(
                            Modifier.fillMaxWidth().clickable { BrowserStore.setEngine(context, i) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = BrowserStore.engine == i, onClick = { BrowserStore.setEngine(context, i) })
                            Text(name)
                        }
                    }
                }
            },
            confirmButton = { TextButton({ dialog = null }) { Text("OK") } }
        )
        "clear" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Saaf karein?") },
            text = { Text("Cookies, login, cache aur history hat jayegi. Bookmarks bache rahenge.") },
            confirmButton = {
                TextButton({
                    dialog = null
                    CookieManager.getInstance().removeAllCookies(null)
                    WebStorage.getInstance().deleteAllData()
                    holder.view?.let { it.clearCache(true); it.clearHistory(); it.clearFormData() }
                    canBack = false
                    canFwd = false
                    say("Saaf ho gaya")
                }) { Text("Saaf karo") }
            },
            dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } }
        )
    }

    dl?.let { r ->
        AlertDialog(
            onDismissRequest = { dl = null },
            title = { Text("Download karein?") },
            text = {
                Text(r.name + if (r.size > 0) "\n" + humanSize(r.size) else "", fontSize = 14.sp)
            },
            confirmButton = { TextButton({ dl = null; startDownload(r) }) { Text("Download") } },
            dismissButton = { TextButton({ dl = null }) { Text("Cancel") } }
        )
    }
}

// Copiado para gen/android pelo scripts/patch-android.mjs.
// A linha "package" é trocada pela do MainActivity gerado pelo Tauri.
package com.workhub.app

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.os.Environment
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import com.google.android.material.snackbar.Snackbar
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.content.FileProvider
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

class MainActivity : TauriActivity() {

  private var mainWebView: WebView? = null

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    mainWebView = webView

    applyDesktopUserAgent(webView)
    installServiceWorkerClient(webView.settings.userAgentString)
    installSharePointDownloads(webView)
    handleWidgetIntent(intent)

    // Mantém a página fora da barra de status, da barra de navegação e do teclado
    // (o Android 15+ força o modo edge-to-edge).
    val content = findViewById<View>(android.R.id.content)
    ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
      val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
      v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
      WindowInsetsCompat.CONSUMED
    }
    ViewCompat.requestApplyInsets(content)
    installTopBar(webView)

    // O login da Microsoft (e a renovação de token do Teams) usa cookies de terceiros.
    CookieManager.getInstance().apply {
      setAcceptCookie(true)
      setAcceptThirdPartyCookies(webView, true)
    }

    webView.settings.apply {
      domStorageEnabled = true
      javaScriptCanOpenWindowsAutomatically = true
      mediaPlaybackRequiresUserGesture = false // áudio de chamadas/reuniões
      setSupportZoom(true)
      builtInZoomControls = true
      displayZoomControls = false
    }

    // Anexos e arquivos baixados vão para a pasta Downloads.
    webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
      if (url.startsWith("blob:") || url.startsWith("data:")) {
        // Anexos do Outlook: o conteúdo só existe dentro da página; o script injetado o lê e
        // manda para cá. (Normalmente o script já pegou o clique e isto nem é chamado.)
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        webView.evaluateJavascript(
          "window.__workhubFetchUrl && window.__workhubFetchUrl(" + JSONObject.quote(url) + ", " +
            JSONObject.quote(name) + ", " + JSONObject.quote(mimeType ?: "") + ")", null)
        return@setDownloadListener
      }
      if (!url.startsWith("http")) {
        Toast.makeText(this, "Este download não é suportado aqui. Abra o arquivo no navegador.", Toast.LENGTH_LONG).show()
        return@setDownloadListener
      }
      try {
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val request = DownloadManager.Request(Uri.parse(url)).apply {
          setMimeType(mimeType)
          CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
          addRequestHeader("User-Agent", userAgent)
          setTitle(name)
          setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
          setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        }
        (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        Toast.makeText(this, "Baixando $name", Toast.LENGTH_SHORT).show()
      } catch (e: Exception) {
        Toast.makeText(this, "Falha no download: ${e.message}", Toast.LENGTH_LONG).show()
      }
    }
  }

  /**
   * User-agent de Edge para Windows com a mesma versão do Chromium da WebView
   * (um número de versão antigo faz o Teams reclamar de navegador desatualizado).
   * Os Client Hints (Sec-CH-UA-*) também passam a dizer Windows/desktop.
   */
  private fun applyDesktopUserAgent(webView: WebView) {
    val major = Regex("""Chrome/(\d+)""").find(WebSettings.getDefaultUserAgent(this))
      ?.groupValues?.get(1) ?: "143"
    webView.settings.userAgentString =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/$major.0.0.0 Safari/537.36 Edg/$major.0.0.0"

    if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
      fun brand(name: String, version: String) = UserAgentMetadata.BrandVersion.Builder()
        .setBrand(name).setMajorVersion(version).setFullVersion("$version.0.0.0").build()
      val metadata = UserAgentMetadata.Builder()
        .setBrandVersionList(listOf(
          brand("Microsoft Edge", major), brand("Chromium", major), brand("Not_A Brand", "24")))
        .setFullVersion("$major.0.0.0")
        .setPlatform("Windows")
        .setPlatformVersion("15.0.0")
        .setArchitecture("x86")
        .setBitness(64)
        .setMobile(false)
        .setModel("")
        .build()
      WebSettingsCompat.setUserAgentMetadata(webView.settings, metadata)
    }
  }

  /**
   * O Android não aplica o user-agent personalizado às requisições feitas por service
   * workers: elas saem com o user-agent móvel da WebView. O service worker do Teams busca
   * a própria página com ele, o servidor responde "navegador não suportado" (302) e a
   * abertura falha com net::ERR_FAILED. Aqui as requisições de página (HTML) que service
   * workers fazem ao Teams são refeitas com o user-agent de desktop. O resto segue normal.
   *
   * Substitui o cliente instalado pelo wry, então repete o bloqueio que ele fazia
   * (service workers não podem acessar o host local do app).
   */
  private fun installServiceWorkerClient(desktopUa: String) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
      !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) return

    ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
      override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
        val host = request.url.host?.lowercase() ?: return null
        if (host == "tauri.localhost") {
          return WebResourceResponse("text/plain", null, 403, "Forbidden",
            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
        }
        val isTeams = host == "teams.cloud.microsoft" || host == "teams.microsoft.com" ||
          host.endsWith(".teams.cloud.microsoft") || host.endsWith(".teams.microsoft.com")
        if (!isTeams || request.method != "GET") return null
        // Páginas: pedidos de HTML ou caminhos sem extensão (ex.: "/", "/v2/", o "app shell"
        // que o service worker busca com fetch()). Arquivos estáticos e APIs seguem normais.
        val accept = request.requestHeaders.entries.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty()
        val path = request.url.path.orEmpty()
        val looksLikePage = !path.substringAfterLast('/').contains('.') && !path.startsWith("/api")
        if (!accept.contains("text/html") && !looksLikePage) return null
        return try { fetchAsDesktop(request, desktopUa) } catch (e: Exception) { null }
      }
    })
  }

  private fun fetchAsDesktop(request: WebResourceRequest, desktopUa: String): WebResourceResponse? {
    val url = request.url.toString()
    val cookies = CookieManager.getInstance()
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.instanceFollowRedirects = false
    conn.connectTimeout = 15000
    conn.readTimeout = 30000
    for ((k, v) in request.requestHeaders) {
      if (k.equals("User-Agent", true) || k.equals("Cookie", true) ||
        k.equals("Accept-Encoding", true) || k.lowercase().startsWith("sec-ch-ua")) continue
      conn.setRequestProperty(k, v)
    }
    conn.setRequestProperty("User-Agent", desktopUa)
    cookies.getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }

    val status = conn.responseCode
    conn.headerFields["Set-Cookie"]?.forEach { cookies.setCookie(url, it) }
    // A WebView não aceita respostas 3xx vindas daqui; nesses casos segue o fluxo normal.
    if (status in 300..399) { conn.disconnect(); return null }

    val body = (if (status >= 400) conn.errorStream else conn.inputStream)?.use { it.readBytes() } ?: ByteArray(0)
    val headers = HashMap<String, String>()
    for ((k, v) in conn.headerFields) {
      if (k == null || v.isNullOrEmpty()) continue
      if (k.equals("Set-Cookie", true) || k.equals("Content-Encoding", true) ||
        k.equals("Content-Length", true) || k.equals("Transfer-Encoding", true) ||
        k.equals("Content-Type", true)) continue
      headers[k] = v.joinToString(", ")
    }
    val contentType = conn.contentType ?: "text/html; charset=utf-8"
    val mime = contentType.substringBefore(';').trim()
    val charset = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE).find(contentType)?.groupValues?.get(1)?.trim()
    val reason = conn.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
    conn.disconnect()
    return WebResourceResponse(mime, charset ?: "utf-8", status, reason, headers, ByteArrayInputStream(body))
  }

  // ---------- Downloads do SharePoint (arquivos do Teams) ----------
  //
  // O Teams baixa arquivos com um POST para .../_layouts/15/download.aspx feito dentro de
  // um iframe, com o token no corpo do formulário e um cookie particionado. O DownloadManager
  // só repete um GET sem nada disso e recebe 401. Então um script injetado no Teams/SharePoint
  // intercepta o formulário: se ele é do mesmo domínio, baixa ali mesmo e envia os bytes;
  // se é de outro domínio (Teams -> SharePoint), envia os campos e o app faz o POST.

  private class PendingDownload(val name: String, val mime: String, val file: File, val out: FileOutputStream)
  private val pendingDownloads = HashMap<JavaScriptReplyProxy, PendingDownload>()
  private val ioExecutor = Executors.newSingleThreadExecutor()

  private fun installSharePointDownloads(webView: WebView) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
      !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    val origins = setOf(
      "https://*.sharepoint.com",
      "https://teams.cloud.microsoft",
      "https://teams.microsoft.com",
      "https://outlook.cloud.microsoft",
      "https://outlook.office.com",
      "https://outlook.office365.com",
    )

    WebViewCompat.addWebMessageListener(webView, "WorkHubDownload", origins) { _, message, sourceOrigin, _, reply ->
      onDownloadMessage(webView, message, sourceOrigin, reply)
    }
    WebViewCompat.addDocumentStartJavaScript(webView, SHAREPOINT_DOWNLOAD_JS, origins)
  }

  private fun onDownloadMessage(webView: WebView, message: WebMessageCompat, sourceOrigin: Uri, reply: JavaScriptReplyProxy) {
    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER) &&
      message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
      val bytes = message.arrayBuffer
      val pending = pendingDownloads[reply] ?: return
      ioExecutor.execute { pending.out.write(bytes) }
      return
    }
    val json = try { JSONObject(message.data ?: return) } catch (e: Exception) { return }
    when (json.optString("t")) {
      "begin" -> {
        pendingDownloads.remove(reply)?.let { old -> ioExecutor.execute { old.out.close(); old.file.delete() } }
        val name = sanitizeFileName(json.optString("name", "download"))
        val file = File.createTempFile("dl-", ".part", cacheDir)
        pendingDownloads[reply] = PendingDownload(name, json.optString("mime", "application/octet-stream"), file, FileOutputStream(file))
        Toast.makeText(this, "Baixando $name", Toast.LENGTH_SHORT).show()
      }
      "chunk64" -> { // alternativa quando a WebView não aceita ArrayBuffer
        val pending = pendingDownloads[reply] ?: return
        val bytes = android.util.Base64.decode(json.optString("d"), android.util.Base64.DEFAULT)
        ioExecutor.execute { pending.out.write(bytes) }
      }
      "end" -> {
        val pending = pendingDownloads.remove(reply) ?: return
        ioExecutor.execute {
          val result = runCatching { pending.out.close(); saveToDownloads(pending) }
          pending.file.delete()
          runOnUiThread {
            result.onSuccess { uri -> showDownloaded(webView, pending.name, pending.mime, uri) }
              .onFailure { Toast.makeText(this, "Falha ao salvar: ${it.message}", Toast.LENGTH_LONG).show() }
          }
        }
      }
      "native" -> nativeFormDownload(webView, json, sourceOrigin)
      "error" -> {
        pendingDownloads.remove(reply)?.let { p -> ioExecutor.execute { p.out.close(); p.file.delete() } }
        Toast.makeText(this, "Falha no download: ${json.optString("msg")}", Toast.LENGTH_LONG).show()
      }
    }
  }

  /** Formulário de download enviado de outro domínio (ex.: Teams -> SharePoint): o app faz o pedido. */
  private fun nativeFormDownload(webView: WebView, json: JSONObject, sourceOrigin: Uri) {
    val url = json.optString("url")
    if (!url.startsWith("https://")) return
    val method = json.optString("method", "POST").uppercase()
    val fields = json.optJSONArray("fields")
    val body = buildString {
      for (i in 0 until (fields?.length() ?: 0)) {
        val pair = fields!!.getJSONArray(i)
        if (isNotEmpty()) append('&')
        append(java.net.URLEncoder.encode(pair.getString(0), "UTF-8")).append('=')
          .append(java.net.URLEncoder.encode(pair.getString(1), "UTF-8"))
      }
    }
    val ua = webView.settings.userAgentString
    Toast.makeText(this, "Baixando…", Toast.LENGTH_SHORT).show()
    ioExecutor.execute {
      val result = runCatching {
        val target = if (method == "GET" && body.isNotEmpty()) url + (if ('?' in url) "&" else "?") + body else url
        val conn = URL(target).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        conn.setRequestProperty("User-Agent", ua)
        conn.setRequestProperty("Origin", sourceOrigin.toString())
        conn.setRequestProperty("Referer", sourceOrigin.toString() + "/")
        CookieManager.getInstance().getCookie(target)?.let { conn.setRequestProperty("Cookie", it) }
        if (method == "POST") {
          conn.doOutput = true
          conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
          conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = conn.responseCode
        if (status !in 200..299) { conn.disconnect(); throw IllegalStateException("HTTP $status") }
        val cd = conn.getHeaderField("Content-Disposition").orEmpty()
        val name = Regex("""filename\*\s*=\s*[^']*''([^;]+)""", RegexOption.IGNORE_CASE).find(cd)
          ?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it.trim('"'), "UTF-8") }
          ?: Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
          ?: Uri.parse(url).lastPathSegment ?: "download"
        val mime = (conn.contentType ?: "application/octet-stream").substringBefore(';').trim()
        val uri = conn.inputStream.use { saveStream(name, mime, it) }
        conn.disconnect()
        Triple(sanitizeFileName(name), mime, uri)
      }
      runOnUiThread {
        result.onSuccess { (name, mime, uri) -> showDownloaded(webView, name, mime, uri) }
          .onFailure { Toast.makeText(this, "Falha no download: ${it.message}", Toast.LENGTH_LONG).show() }
      }
    }
  }

  private fun sanitizeFileName(name: String): String =
    name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().ifEmpty { "download" }.take(150)

  /** Copia para a pasta pública Downloads (Android 10+) ou para a pasta Downloads do app. */
  private fun saveToDownloads(p: PendingDownload): Uri =
    p.file.inputStream().use { saveStream(p.name, p.mime, it) }

  private fun saveStream(rawName: String, mime: String, input: java.io.InputStream): Uri {
    val name = sanitizeFileName(rawName)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        put(MediaStore.Downloads.IS_PENDING, 1)
      }
      val resolver = contentResolver
      val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IllegalStateException("MediaStore recusou o arquivo")
      try {
        resolver.openOutputStream(uri)!!.use { out -> input.copyTo(out) }
      } catch (e: Exception) {
        resolver.delete(uri, null, null); throw e
      }
      values.clear()
      values.put(MediaStore.Downloads.IS_PENDING, 0)
      resolver.update(uri, values, null, null)
      return uri
    }
    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!
    var target = File(dir, name)
    var n = 1
    while (target.exists()) target = File(dir, "${File(name).nameWithoutExtension} (${n++}).${File(name).extension}")
    target.outputStream().use { out -> input.copyTo(out) }
    return FileProvider.getUriForFile(this, "$packageName.fileprovider", target)
  }

  private fun showDownloaded(webView: WebView, name: String, mime: String, uri: Uri) {
    val type = if (mime == "application/octet-stream" || mime.isBlank())
      MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"
    else mime
    Snackbar.make(webView, "Salvo em Downloads: $name", Snackbar.LENGTH_LONG)
      .setAction("Abrir") {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(intent, name)) } catch (e: Exception) {
          Toast.makeText(this, "Nenhum app para abrir este arquivo", Toast.LENGTH_SHORT).show()
        }
      }.show()
  }

  // ---------- Barra superior (Teams, E-mail e Agenda) ----------
  // Nativa, acima da WebView: injetada na página, ficaria por cima do layout do Teams/Outlook.

  private var topBar: View? = null
  private var topBarTitle: TextView? = null
  private var clearHistoryOnHome = false

  private fun installTopBar(webView: WebView) {
    val density = resources.displayMetrics.density
    val height = (52 * density).toInt()

    val bar = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setBackgroundColor(TOP_BAR_COLOR)
      elevation = 4 * density
      visibility = View.GONE
      isClickable = true // não deixa o toque passar para a página
    }
    val back = ImageButton(this).apply {
      setImageResource(R.drawable.workhub_ic_back)
      val ripple = TypedValue()
      theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
      setBackgroundResource(ripple.resourceId)
      contentDescription = "Voltar ao início"
      setOnClickListener { goHome(webView) }
    }
    bar.addView(back, LinearLayout.LayoutParams(height, height))
    val title = TextView(this).apply {
      setTextColor(Color.WHITE)
      textSize = 18f
      typeface = Typeface.DEFAULT_BOLD
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      setPadding((4 * density).toInt(), 0, (16 * density).toInt(), 0)
    }
    bar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    topBar = bar
    topBarTitle = title
    // O wry chama setContentView(webView) logo depois deste callback, o que apagaria a barra:
    // ela entra no próximo ciclo, por cima da WebView.
    webView.post {
      val content = findViewById<ViewGroup>(android.R.id.content)
      content.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, Gravity.TOP))
      updateTopBar(webView)
    }
  }

  override fun onWebViewHistoryChanged(webView: WebView) {
    super.onWebViewHistoryChanged(webView)
    if (clearHistoryOnHome && isHomeUrl(webView.url)) {
      // Na tela inicial, "voltar" do Android não deve retornar ao Teams/Outlook.
      clearHistoryOnHome = false
      webView.post { webView.clearHistory() }
    }
    updateTopBar(webView)
  }

  private fun goHome(webView: WebView) {
    clearHistoryOnHome = true
    webView.loadUrl(HOME_URL + "?home=1")
  }

  private fun isHomeUrl(url: String?): Boolean =
    url == null || url.startsWith(HOME_URL) || url.startsWith("tauri://localhost") || url == "about:blank"

  private fun updateTopBar(webView: WebView) {
    val bar = topBar ?: return
    val url = webView.url
    val show = !isHomeUrl(url)
    bar.visibility = if (show) View.VISIBLE else View.GONE
    topBarTitle?.text = serviceTitle(url)

    (webView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
      val top = if (show) bar.layoutParams.height else 0
      if (lp.topMargin != top) {
        lp.topMargin = top
        webView.layoutParams = lp
      }
    }

    // Área da barra de status/navegação: escura junto com a barra; na tela inicial, a do tema.
    val content = findViewById<View>(android.R.id.content)
    val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
      Configuration.UI_MODE_NIGHT_YES
    if (show) content.setBackgroundColor(TOP_BAR_COLOR) else content.background = null
    WindowCompat.getInsetsController(window, window.decorView).apply {
      isAppearanceLightStatusBars = !show && !night
      isAppearanceLightNavigationBars = !show && !night
    }
  }

  private fun serviceTitle(url: String?): String {
    val uri = url?.let { Uri.parse(it) } ?: return ""
    val host = uri.host.orEmpty()
    val path = uri.path.orEmpty()
    return when {
      host.startsWith("teams.") -> "Teams"
      host.startsWith("outlook.") && path.startsWith("/calendar") -> "Agenda"
      host.startsWith("outlook.") -> "E-mail"
      host.startsWith("login.") -> "Entrar"
      host.endsWith(".sharepoint.com") -> "SharePoint"
      else -> host
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleWidgetIntent(intent)
  }

  /** Toque no widget de agenda: abre a Agenda do Outlook (no dia do compromisso, se houver). */
  private fun handleWidgetIntent(intent: Intent?) {
    if (intent?.action != AgendaWidgetProvider.ACTION_OPEN_CALENDAR) return
    val webView = mainWebView ?: return
    val url = AgendaWidgetProvider.calendarUrl(intent.getStringExtra(AgendaWidgetProvider.EXTRA_DATE))
    intent.action = Intent.ACTION_MAIN // não reabrir se a activity for recriada
    // Na abertura do app, espera o Tauri começar a carregar a tela inicial e a substitui.
    fun go(tries: Int) {
      if (webView.url != null || tries >= 50) webView.loadUrl(url)
      else webView.postDelayed({ go(tries + 1) }, 100)
    }
    go(0)
  }

  override fun onPause() {
    super.onPause()
    // Garante que a sessão (login) seja gravada em disco.
    CookieManager.getInstance().flush()
  }

  companion object {
    private const val HOME_URL = "http://tauri.localhost/"
    private val TOP_BAR_COLOR = Color.rgb(0x20, 0x1F, 0x1E)

    /** Injetado só no Teams, SharePoint e Outlook (veja installSharePointDownloads). */
    private val SHAREPOINT_DOWNLOAD_JS = """
      (function () {
        if (window.__workhubDl || !window.WorkHubDownload) return;
        window.__workhubDl = true;
        var RX = /\/_layouts\/15\/download\.aspx/i;
        var CHUNK = 1024 * 1024;

        function fileName(cd, url) {
          var m = /filename\*\s*=\s*[^']*''([^;]+)/i.exec(cd);
          if (m) { try { return decodeURIComponent(m[1].replace(/"/g, "")); } catch (e) {} }
          m = /filename\s*=\s*"?([^";]+)"?/i.exec(cd);
          if (m) return m[1];
          return decodeURIComponent((url.split("?")[0].split("/").pop()) || "download");
        }

        function send(name, mime, buf) {
          WorkHubDownload.postMessage(JSON.stringify({ t: "begin", name: name, mime: mime, size: buf.byteLength }));
          var binary = true;
          for (var i = 0; i < buf.byteLength; i += CHUNK) {
            var part = buf.slice(i, i + CHUNK);
            if (binary) {
              try { WorkHubDownload.postMessage(part); continue; } catch (e) { binary = false; }
            }
            var bytes = new Uint8Array(part), s = "";
            for (var j = 0; j < bytes.length; j += 0x8000) s += String.fromCharCode.apply(null, bytes.subarray(j, j + 0x8000));
            WorkHubDownload.postMessage(JSON.stringify({ t: "chunk64", d: btoa(s) }));
          }
          WorkHubDownload.postMessage(JSON.stringify({ t: "end" }));
        }

        function handle(form, ev) {
          if (!form || !form.action || !RX.test(form.action)) return false;
          if (ev) ev.preventDefault();
          var method = (form.method || "GET").toUpperCase();
          if (new URL(form.action, location.href).origin !== location.origin) {
            var fields = [];
            new FormData(form).forEach(function (v, k) { if (typeof v === "string") fields.push([k, v]); });
            WorkHubDownload.postMessage(JSON.stringify({ t: "native", url: new URL(form.action, location.href).href, method: method, fields: fields }));
            return true;
          }
          var data = new URLSearchParams(new FormData(form));
          var url = form.action, init = { method: method, credentials: "include" };
          if (method === "POST") init.body = data;
          else url += (url.indexOf("?") < 0 ? "?" : "&") + data.toString();
          fetch(url, init).then(function (r) {
            if (!r.ok) throw new Error("HTTP " + r.status);
            var name = fileName(r.headers.get("content-disposition") || "", r.url);
            var mime = (r.headers.get("content-type") || "application/octet-stream").split(";")[0];
            return r.arrayBuffer().then(function (buf) { send(name, mime, buf); });
          }).catch(function (e) {
            WorkHubDownload.postMessage(JSON.stringify({ t: "error", msg: String(e && e.message || e) }));
          });
          return true;
        }

        // Links blob:/data: (anexos do Outlook): lê o conteúdo aqui e envia ao app.
        function fetchUrl(href, name, mime) {
          fetch(href).then(function (r) { return r.blob(); }).then(function (b) {
            return b.arrayBuffer().then(function (buf) {
              send(name || "download", (mime || b.type || "application/octet-stream").split(";")[0], buf);
            });
          }).catch(function (e) {
            WorkHubDownload.postMessage(JSON.stringify({ t: "error", msg: String(e && e.message || e) }));
          });
        }
        window.__workhubFetchUrl = fetchUrl;

        function handleAnchor(a, ev) {
          if (!a || !a.href || !/^(blob|data):/i.test(a.href)) return false;
          if (ev) { ev.preventDefault(); ev.stopImmediatePropagation(); }
          fetchUrl(a.href, a.getAttribute("download") || "", a.type || "");
          return true;
        }
        var origClick = HTMLAnchorElement.prototype.click;
        HTMLAnchorElement.prototype.click = function () {
          if (!handleAnchor(this)) return origClick.apply(this, arguments);
        };
        document.addEventListener("click", function (e) {
          var a = e.target && e.target.closest ? e.target.closest("a[href]") : null;
          if (a) handleAnchor(a, e);
        }, true);

        var origSubmit = HTMLFormElement.prototype.submit;
        HTMLFormElement.prototype.submit = function () {
          if (!handle(this)) return origSubmit.apply(this, arguments);
        };
        document.addEventListener("submit", function (e) { handle(e.target, e); }, true);
      })();
    """.trimIndent()
  }
}

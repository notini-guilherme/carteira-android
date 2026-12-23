package br.app.carteira

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.print.PrintAttributes
import android.print.PrintManager
import org.json.JSONObject

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Consulta de cotacoes feita pelo aplicativo (sem as regras de CORS do navegador).
 * So aceita enderecos https das fontes gratuitas usadas pela carteira.
 */
// 4.4.1 (177): imprimir / salvar em PDF (checklist do Imposto de Renda). O WebView nao faz window.print(),
// entao o app monta a pagina numa tela invisivel e abre a impressao do Android (tem "Salvar como PDF").
class PrintBridge(private val act: android.app.Activity) {
    private var keep: WebView? = null
    @JavascriptInterface
    fun print(title: String, html: String): String {
        act.runOnUiThread {
            try {
                val w = WebView(act)
                w.settings.javaScriptEnabled = false
                var done = false
                w.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        if (done) return
                        done = true
                        val name = if (title.isBlank()) "STOX3" else title
                        val pm = act.getSystemService(Context.PRINT_SERVICE) as PrintManager
                        pm.print(name, view.createPrintDocumentAdapter(name),
                            PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
                    }
                }
                keep = w
                w.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            } catch (e: Exception) {
            }
        }
        return "ok"
    }
}

class HttpBridge(private val web: WebView) {

    // v4.5: 6 consultas ao mesmo tempo (antes 2: a tela esperava em fila) e a conexao fica aberta para a proxima consulta ao mesmo site
    private val pool = Executors.newFixedThreadPool(6)

    private val allowed = setOf(
        "brapi.dev",
        "data-api.binance.vision",
        "api.binance.com",
        "api.mercadobitcoin.net",
        "olinda.bcb.gov.br",
        "api.bcb.gov.br",
        "news.google.com",
        "newsdata.io",
        "eodhd.com",
        "query1.finance.yahoo.com",
        "query2.finance.yahoo.com",
        "cotacao.b3.com.br",
        "servicodados.ibge.gov.br",
        // noticias de reserva, quando o Google Noticias nao responde
        "www.bing.com",
        "www.infomoney.com.br"
    )

    @JavascriptInterface
    fun get(id: String, url: String) {
        pool.execute {
            var status = 0
            var body = ""
            try {
                val u = URL(url)
                if (u.protocol == "https" && u.host in allowed) {
                    val c = u.openConnection() as HttpURLConnection
                    c.requestMethod = "GET"
                    c.connectTimeout = 10000
                    c.readTimeout = 15000
                    c.setRequestProperty("Accept", "application/json, application/rss+xml, application/xml;q=0.9, */*;q=0.8")
                    c.setRequestProperty("User-Agent", if (u.host.endsWith("finance.yahoo.com")) "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36" else "CarteiraApp/1.0")
                    status = c.responseCode
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                }
            } catch (e: Exception) {
                status = 0
                body = ""
            }
            val js = "window.__qxDone(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(body) + ")"
            web.post { web.evaluateJavascript(js, null) }
        }
    }

    /** Servicos que leem a nota de corretagem (foto ou PDF) com a chave do proprio usuario. So estes enderecos e estes cabecalhos passam. */
    private val postHosts = setOf(
        "generativelanguage.googleapis.com",
        "api.anthropic.com"
    )

    private val postHeaders = setOf(
        "content-type",
        "x-goog-api-key",
        "x-api-key",
        "anthropic-version",
        "anthropic-dangerous-direct-browser-access"
    )

    @JavascriptInterface
    fun post(id: String, url: String, headers: String, payload: String) {
        pool.execute {
            var status = 0
            var body = ""
            try {
                val u = URL(url)
                if (u.protocol == "https" && u.host in postHosts) {
                    val c = u.openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 15000
                    c.readTimeout = 120000
                    c.doOutput = true
                    c.setRequestProperty("Accept", "application/json")
                    c.setRequestProperty("User-Agent", "CarteiraApp/1.0")
                    val hj = JSONObject(headers)
                    val names = hj.keys()
                    while (names.hasNext()) {
                        val n = names.next()
                        if (n.lowercase() in postHeaders) c.setRequestProperty(n, hj.getString(n))
                    }
                    c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    status = c.responseCode
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                }
            } catch (e: Exception) {
                status = 0
                body = ""
            }
            val js = "window.__qxDone(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(body) + ")"
            web.post { web.evaluateJavascript(js, null) }
        }
    }

    /** Login e arquivo do Google Drive (sincronizacao entre aparelhos). So estes enderecos, estes metodos e estes cabecalhos passam. */
    private val googleHosts = setOf(
        "oauth2.googleapis.com",
        "www.googleapis.com"
    )

    private val googleHeaders = setOf(
        "content-type",
        "authorization"
    )

    @JavascriptInterface
    fun request(id: String, method: String, url: String, headers: String, payload: String) {
        pool.execute {
            var status = 0
            var body = ""
            try {
                val u = URL(url)
                val m = method.uppercase()
                if (u.protocol == "https" && u.host in googleHosts && (m == "GET" || m == "POST" || m == "DELETE")) {
                    val c = u.openConnection() as HttpURLConnection
                    c.requestMethod = m
                    c.connectTimeout = 15000
                    c.readTimeout = 60000
                    c.setRequestProperty("Accept", "application/json")
                    c.setRequestProperty("User-Agent", "CarteiraApp/1.0")
                    val hj = JSONObject(headers)
                    val names = hj.keys()
                    while (names.hasNext()) {
                        val n = names.next()
                        if (n.lowercase() in googleHeaders) c.setRequestProperty(n, hj.getString(n))
                    }
                    if (m == "POST") {
                        c.doOutput = true
                        c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    }
                    status = c.responseCode
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                }
            } catch (e: Exception) {
                status = 0
                body = ""
            }
            val js = "window.__qxDone(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(body) + ")"
            web.post { web.evaluateJavascript(js, null) }
        }
    }

    /** v4.5: igual ao request, mas o corpo vem em base64 (arquivo binario, ex.: a planilha .xlsx) e aceita PUT (atualizar o mesmo arquivo no Drive). */
    @JavascriptInterface
    fun requestB64(id: String, method: String, url: String, headers: String, payloadB64: String) {
        pool.execute {
            var status = 0
            var body = ""
            try {
                val u = URL(url)
                val m = method.uppercase()
                if (u.protocol == "https" && u.host in googleHosts && (m == "GET" || m == "POST" || m == "PUT" || m == "DELETE")) {
                    val c = u.openConnection() as HttpURLConnection
                    c.requestMethod = m
                    c.connectTimeout = 15000
                    c.readTimeout = 90000
                    c.setRequestProperty("Accept", "application/json")
                    c.setRequestProperty("User-Agent", "CarteiraApp/1.0")
                    val hj = JSONObject(headers)
                    val names = hj.keys()
                    while (names.hasNext()) {
                        val n = names.next()
                        if (n.lowercase() in googleHeaders) c.setRequestProperty(n, hj.getString(n))
                    }
                    if (m == "POST" || m == "PUT") {
                        val bytes = if (payloadB64.isEmpty()) ByteArray(0) else android.util.Base64.decode(payloadB64, android.util.Base64.DEFAULT)
                        c.doOutput = true
                        c.setFixedLengthStreamingMode(bytes.size)
                        c.outputStream.use { it.write(bytes) }
                    }
                    status = c.responseCode
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                }
            } catch (e: Exception) {
                status = 0
                body = ""
            }
            val js = "window.__qxDone(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(body) + ")"
            web.post { web.evaluateJavascript(js, null) }
        }
    }
}

/** Salva o arquivo de backup na pasta Downloads do celular. Devolve "" se deu certo, ou o motivo do erro. */
class FilesBridge(private val ctx: Context) {

    /** v4.5: salva um arquivo binario (base64) na pasta Downloads, ex.: a planilha em Excel. Devolve "" se deu certo. */
    @JavascriptInterface
    fun saveFile(name: String, mime: String, b64: String): String {
        return try {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "nao foi possivel criar o arquivo"
            val out = ctx.contentResolver.openOutputStream(uri) ?: return "nao foi possivel gravar"
            out.use { it.write(bytes) }
            ""
        } catch (e: Exception) {
            e.message ?: "erro"
        }
    }

    @JavascriptInterface
    fun saveText(name: String, text: String): String {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "nao foi possivel criar o arquivo"
            val out = ctx.contentResolver.openOutputStream(uri) ?: return "nao foi possivel gravar"
            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ""
        } catch (e: Exception) {
            e.message ?: "erro"
        }
    }

    /** v4.0: compartilha uma imagem (o mapa da carteira). Grava em Imagens/STOX3 e abre a janela de compartilhar. */
    @JavascriptInterface
    fun shareImage(name: String, b64: String): String {
        return try {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/STOX3")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return "nao foi possivel criar a imagem"
            val out = ctx.contentResolver.openOutputStream(uri) ?: return "nao foi possivel gravar"
            out.use { it.write(bytes) }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "Compartilhar").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ctx.startActivity(chooser)
            ""
        } catch (e: Exception) {
            e.message ?: "erro"
        }
    }

    /** Abre a janela de compartilhar do Android (WhatsApp, e-mail, etc.). Devolve "" se deu certo, ou o motivo do erro. */
    @JavascriptInterface
    fun shareText(title: String, text: String): String {
        return try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(send, title).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ctx.startActivity(chooser)
            ""
        } catch (e: Exception) {
            e.message ?: "erro"
        }
    }
}

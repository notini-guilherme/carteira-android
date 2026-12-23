package br.app.carteira

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Avisos da abertura e do fechamento do mercado, com o resultado da carteira de acoes em %.
 * A pagina entrega um resumo das posicoes (codigo, quantidade, custo) em config(); um trabalho periodico do
 * WorkManager (a cada 15 min) confere o horario e, na janela certa e uma vez por dia, consulta as cotacoes e avisa.
 */
object Notify {

    const val CHANNEL = "mercado"
    private const val PREFS = "stox3_nt"
    private const val WORK = "stox3-nt"
    // cotacao com ~15 min de atraso: as 10h25 ja chegaram os primeiros negocios; as 18h20 ja chegou o preco final do fechamento
    private const val OPEN_FROM = 10 * 60 + 25
    private const val OPEN_TO = 12 * 60 + 30
    private const val CLOSE_FROM = 18 * 60 + 20
    private const val CLOSE_TO = 21 * 60
    private val SP: TimeZone = TimeZone.getTimeZone("America/Sao_Paulo")
    private val BR = Locale("pt", "BR")

    private class Quote(val p: Double, val prev: Double, val t: Long)

    private sealed class Out {
        class Ok(val title: String, val body: String) : Out()
        object Closed : Out()
        object NoData : Out()
    }

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val ch = NotificationChannel(CHANNEL, "Mercado e alertas", NotificationManager.IMPORTANCE_DEFAULT)
                ch.description = "Resumo na abertura e no fechamento, alertas de alta e queda e aviso de proventos"
                nm.createNotificationChannel(ch)
            }
        }
    }

    fun allowed(ctx: Context): Boolean = NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    /** Chamado pela pagina: liga/desliga os avisos e guarda o resumo das posicoes. */
    fun configure(ctx: Context, open: Boolean, close: Boolean, snap: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("open", open)
            .putBoolean("close", close)
            .putString("snap", snap)
            .putBoolean("rules", rulesOn(snap))
            .apply()
        schedule(ctx)
    }

    fun schedule(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wm = WorkManager.getInstance(ctx)
        if (sp.getBoolean("open", false) || sp.getBoolean("close", false) || sp.getBoolean("rules", false)) {
            val req = PeriodicWorkRequest.Builder(NotifWorker::class.java, 15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork(WORK)
        }
    }

    /** Botao "Enviar notificacao de teste": roda agora, ignorando horario e feriado. */
    fun runNow(ctx: Context) {
        val req = OneTimeWorkRequest.Builder(NotifWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putBoolean("test", true).build())
            .build()
        WorkManager.getInstance(ctx).enqueue(req)
    }

    private fun dayKey(c: Calendar): String =
        String.format(Locale.US, "%04d%02d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))

    /** 4.4.1 (230): antes do 1o negocio do dia (cotacoes com ~30 min de atraso) a brapi pode mandar a hora de AGORA
     *  com o preco e a variacao de ONTEM. Se o fechamento anterior (prev) e o mesmo da ultima leitura de um dia anterior,
     *  a cotacao ainda e do pregao de ontem: nao conta como "hoje" (nem no aviso de abertura, nem nos alertas de alta/queda). */
    private var LQ: SharedPreferences? = null
    private fun fresh(tk: String, q: Quote, now: Calendar): Boolean {
        if (!sameDay(q.t, now)) return false
        val sp = LQ ?: return true
        val today = dayKey(now)
        val k = "lq_" + tk
        val a = (sp.getString(k, "") ?: "").split("|")
        if (a.size == 2 && a[0] != today) {
            val v0 = a[1].toDoubleOrNull() ?: -1.0
            if (v0 > 0 && Math.abs(v0 - q.prev) <= v0 * 1e-6) return false
        }
        if (a.size != 2 || a[0] != today || (a[1].toDoubleOrNull() ?: -1.0) != q.prev) sp.edit().putString(k, today + "|" + q.prev).apply()
        return true
    }

    private fun sameDay(ms: Long, ref: Calendar): Boolean {
        if (ms <= 0L) return false
        val c = Calendar.getInstance(SP)
        c.timeInMillis = ms
        return dayKey(c) == dayKey(ref)
    }

    /** Executado pelo WorkManager a cada 15 minutos (ou pelo teste). */
    fun tick(ctx: Context, test: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        LQ = sp
        val snap = sp.getString("snap", "") ?: ""
        val now = Calendar.getInstance(SP)
        if (test) {
            val out = compose(snap, "close", now, true)
            when (out) {
                is Out.Ok -> post(ctx, 3, "Teste: " + out.title, out.body)
                is Out.Closed -> post(ctx, 3, "STOX3", "Não encontrei cotações para testar.")
                is Out.NoData -> post(ctx, 3, "STOX3", "Não consegui buscar as cotações agora. Confira a internet e tente de novo em alguns minutos.")
            }
            return
        }
        val mins = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val day = dayKey(now)
        try {
            cryptoDigest(ctx, sp, snap, mins, day)
        } catch (e: Exception) {
            // o resumo da cripto nao pode derrubar os outros avisos
        }
        val dow = now.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY || b3Hol(now)) return
        for (kind in arrayOf("open", "close")) {
            if (!sp.getBoolean(kind, false)) continue
            val from = if (kind == "open") OPEN_FROM else CLOSE_FROM
            val to = if (kind == "open") OPEN_TO else CLOSE_TO
            if (mins < from || mins > to) continue
            if (sp.getString("done_" + kind, "") == day) continue
            val tr = sp.getString("tries_" + kind, "") ?: ""
            val tries = if (tr.startsWith(day + ":")) (tr.substring(day.length + 1).toIntOrNull() ?: 0) else 0
            if (tries >= 4) continue
            sp.edit().putString("tries_" + kind, day + ":" + (tries + 1)).apply()
            when (val out = compose(snap, kind, now, false)) {
                is Out.Ok -> {
                    post(ctx, if (kind == "open") 1 else 2, out.title, out.body)
                    sp.edit().putString("done_" + kind, day).apply()
                }
                // na abertura, sem nenhum negocio ainda nao quer dizer feriado: tenta de novo ate 11h15
                is Out.Closed -> if (!(kind == "open" && mins < 11 * 60 + 15)) sp.edit().putString("done_" + kind, day).apply()
                is Out.NoData -> { /* tenta de novo no proximo ciclo */ }
            }
        }
        try {
            alerts(ctx, sp, snap, now, mins, day)
        } catch (e: Exception) {
            // um erro nos avisos de movimento nao pode derrubar o resumo de abertura e fechamento
        }
    }


    // ---------------------------------------------------------------------------------------------
    // Avisos de movimento (carteira, ativos, favoritos, cripto) e de proventos, com limite de frequencia.
    // As regras vem da pagina dentro do resumo: {"r":{"pd":2,"pdir":"b","ad":3,"adir":"b","fv":3,"cr":5,"ev":1,"fq":"d","cap":5}}
    // (0 = desligado). Nenhum valor investido aparece: so o preco do ativo agora (v3.3).
    // ---------------------------------------------------------------------------------------------
    private const val AL_FROM = 10 * 60 + 25
    private const val AL_TO = 18 * 60 + 5

    private fun rulesOn(snapJson: String): Boolean {
        val snap = try { JSONObject(snapJson) } catch (e: Exception) { return false }
        val r = snap.optJSONObject("r") ?: return false
        return r.optDouble("pd", 0.0) > 0 || r.optDouble("ad", 0.0) > 0 || r.optDouble("fv", 0.0) > 0 ||
            r.optDouble("cr", 0.0) > 0 || r.optInt("ev", 0) > 0 || ((snap.optJSONArray("dc")?.length() ?: 0) > 0) ||
            snap.optInt("c8", 0) > 0 || snap.optInt("c21", 0) > 0
    }

    private fun dirOk(d: Double, dir: String): Boolean = when (dir) {
        "d" -> d < 0
        "u" -> d > 0
        else -> true
    }

    private fun lastBand(sp: SharedPreferences, key: String, day: String): Int {
        val s = sp.getString(key, "") ?: ""
        return if (s.startsWith(day + ":")) (s.substring(day.length + 1).toIntOrNull() ?: 0) else 0
    }

    /** Faixa atingida (1 = passou do limite, 2 = passou do dobro...). 0 = nao passou ou ja avisou (conforme a frequencia). */
    private fun newBand(sp: SharedPreferences, key: String, day: String, absPct: Double, thr: Double, fq: String): Int {
        if (!(thr > 0)) return 0
        val band = (absPct / thr).toInt()
        if (band < 1) return 0
        val last = lastBand(sp, key, day)
        if (last >= 1 && (fq != "b" || band <= last)) return 0
        return band
    }

    private fun capLeft(sp: SharedPreferences, day: String, cap: Int): Boolean {
        if (cap <= 0) return true
        return lastBand(sp, "cnt", day) < cap
    }

    private fun capUse(sp: SharedPreferences, day: String) {
        sp.edit().putString("cnt", day + ":" + (lastBand(sp, "cnt", day) + 1)).apply()
    }

    private class Hit(val name: String, val pct: Double, val key: String, val band: Int, val px: Double = 0.0, val cur: String = "R$")
    private class CQ(val pct: Double, val px: Double, val cur: String)

    private fun decripto(ctx: Context, sp: SharedPreferences, root: JSONObject, now: Calendar, mins: Int, day: String) {
        val dc = root.optJSONArray("dc") ?: return
        if (dc.length() == 0 || mins < 9 * 60 || mins > 20 * 60 || sp.getString("done_dc", "") == day) return
        val t0 = Calendar.getInstance(SP)
        t0.set(now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH), 12, 0, 0)
        for (i in 0 until dc.length()) {
            val row = dc.optJSONArray(i) ?: continue
            val due = row.optString(1, "")
            val lab = row.optString(2, row.optString(0, ""))
            if (due.length != 10) continue
            val c = Calendar.getInstance(SP)
            c.set(due.substring(0, 4).toInt(), due.substring(5, 7).toInt() - 1, due.substring(8, 10).toInt(), 12, 0, 0)
            val days = Math.round((c.timeInMillis - t0.timeInMillis) / 86400000.0).toInt()
            val dd = due.substring(8, 10) + "/" + due.substring(5, 7) + "/" + due.substring(0, 4)
            if (days > 5 || days < -7) continue
            val title = when {
                days > 1 -> "DeCripto de $lab vence em $days dias"
                days == 1 -> "DeCripto de $lab vence amanhã"
                days == 0 -> "DeCripto de $lab vence hoje"
                else -> "DeCripto de $lab está atrasada"
            }
            post(ctx, 13, title, "Suas operações em corretora estrangeira ou carteira própria passaram de R$ 35 mil no mês. Entregue no e-CAC até $dd" + (if (days < 0) " (já passou)" else "") + ". A multa por atraso começa em R$ 100. Depois, marque como entregue no STOX3, em Cripto, Declarar IR.")
            sp.edit().putString("done_dc", day).apply()
            return
        }
    }

    /** Preco do ativo agora (nao o valor investido): "R$ 36,80", "US$ 0,123456" */
    private fun money(v: Double, cur: String): String {
        if (!(v > 0)) return ""
        val s = if (v >= 1) String.format(BR, "%,.2f", v) else String.format(BR, "%.8f", v).trimEnd('0').let { if (it.endsWith(",")) it + "00" else it }
        return "$cur $s"
    }

    private fun moved(d: Double): String = (if (d < 0) "caiu " else "subiu ") + String.format(BR, "%.1f%%", Math.abs(d))

    /** Um ativo so: titulo "PETR4 caiu 5,2% hoje" e texto "Agora: R$ 36,80" */
    private fun oneTitle(h: Hit, pre: String, suf: String): String = pre + h.name + " " + moved(h.pct) + suf
    private fun oneBody(h: Hit, extra: String): String {
        val m = money(h.px, h.cur)
        return (if (m.isNotEmpty()) "Agora: $m" else "Variação de " + pct(h.pct)) + extra
    }

    private fun listText(hits: List<Hit>): String {
        val sorted = hits.sortedByDescending { Math.abs(it.pct) }
        val sb = StringBuilder()
        var n = 0
        for (h in sorted) {
            if (n >= 5) break
            if (n > 0) sb.append(" · ")
            sb.append(h.name).append(' ').append(pct(h.pct))
            val m = money(h.px, h.cur)
            if (m.isNotEmpty()) sb.append(" (agora ").append(m).append(')')
            n++
        }
        if (sorted.size > n) sb.append(" · +").append(sorted.size - n)
        return sb.toString()
    }

    private fun alerts(ctx: Context, sp: SharedPreferences, snap: String, now: Calendar, mins: Int, day: String) {
        val root = try { JSONObject(snap) } catch (e: Exception) { return }
        val r = root.optJSONObject("r") ?: return
        val key = root.optString("k", "")
        val fq = r.optString("fq", "d")
        val cap = r.optInt("cap", 0)
        val pd = r.optDouble("pd", 0.0)
        val ad = r.optDouble("ad", 0.0)
        val fv = r.optDouble("fv", 0.0)
        val cr = r.optDouble("cr", 0.0)
        val pdir = r.optString("pdir", "b")
        val adir = r.optString("adir", "b")
        val iso = String.format(Locale.US, "%04d-%02d-%02d", now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))

        // proventos de hoje (data com, data ex, pagamento): uma vez por dia
        if (r.optInt("ev", 0) > 0 && mins >= 9 * 60 && mins <= 20 * 60 && sp.getString("done_ev", "") != day) {
            val ev = root.optJSONArray("e")
            if (ev != null) {
                val com = ArrayList<String>()
                val ex = ArrayList<String>()
                val pay = ArrayList<String>()
                val res = ArrayList<String>()
                for (i in 0 until ev.length()) {
                    val row = ev.optJSONArray(i) ?: continue
                    if (row.optString(1, "") != iso) continue
                    val tk = row.optString(0, "")
                    when (row.optString(2, "")) {
                        "com" -> com.add(tk)
                        "ex" -> ex.add(tk)
                        "pag" -> pay.add(tk)
                        "res" -> res.add(tk)
                    }
                }
                if (com.isNotEmpty() || ex.isNotEmpty() || pay.isNotEmpty()) {
                    val parts = ArrayList<String>()
                    if (pay.isNotEmpty()) parts.add("Pagamento previsto hoje: " + pay.joinToString(", "))
                    if (com.isNotEmpty()) parts.add("Data com hoje (último dia para ter direito): " + com.joinToString(", "))
                    if (ex.isNotEmpty()) parts.add("Data ex hoje: " + ex.joinToString(", "))
                    post(ctx, 13, "Proventos de hoje", parts.joinToString(". ") + ". Confira no extrato da corretora.")
                    sp.edit().putString("done_ev", day).apply()
                }
                if (res.isNotEmpty()) {
                    post(ctx, 12, "Resultados de hoje", "Divulgação de resultados prevista para hoje: " + res.joinToString(", ") + ". A data pode mudar: confira no site da empresa.")
                    sp.edit().putString("done_ev", day).apply()
                }
            }
        }

        // DeCripto: lembrete nos 5 dias antes do prazo e na semana depois, uma vez por dia, das 9h as 20h
        try { decripto(ctx, sp, root, now, mins, day) } catch (e: Exception) { }

        val dow = now.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY || b3Hol(now)) return
        if (mins < AL_FROM || mins > AL_TO) return
        if (!(pd > 0 || ad > 0 || fv > 0 || cr > 0)) return

        val cache = HashMap<String, Quote?>()
        fun quote(tk: String): Quote? {
            if (cache.containsKey(tk)) return cache[tk]
            val q = try { fetch(tk, key) } catch (e: Exception) { null }
            cache[tk] = q
            try { Thread.sleep(150) } catch (e: Exception) { }
            return q
        }

        val rows = root.optJSONArray("p")

        // carteira de acoes (no total) e ativos da carteira
        if ((pd > 0 || ad > 0) && rows != null && rows.length() > 0) {
            var dayChg = 0.0
            var dayBase = 0.0
            var todayN = 0
            var bestT = ""
            var bestP = Double.NEGATIVE_INFINITY
            var worstT = ""
            var worstP = Double.POSITIVE_INFINITY
            val hits = ArrayList<Hit>()
            val n = Math.min(rows.length(), 40)
            for (i in 0 until n) {
                val row = rows.optJSONArray(i) ?: continue
                val tk = row.optString(0, "")
                val qty = row.optDouble(1, 0.0)
                if (tk.isEmpty() || !(qty > 0)) continue
                val q = quote(tk) ?: continue
                if (!fresh(tk, q, now)) continue
                todayN++
                dayChg += qty * (q.p - q.prev)
                dayBase += qty * q.prev
                val d = (q.p / q.prev - 1) * 100
                if (d > bestP) { bestP = d; bestT = tk }
                if (d < worstP) { worstP = d; worstT = tk }
                if (ad > 0 && dirOk(d, adir)) {
                    val b = newBand(sp, "ad_" + tk, day, Math.abs(d), ad, fq)
                    if (b > 0) hits.add(Hit(tk, d, "ad_" + tk, b, q.p))
                }
            }
            if (pd > 0 && todayN > 0 && dayBase > 0) {
                val dp = dayChg / dayBase * 100
                if (dirOk(dp, pdir) && capLeft(sp, day, cap)) {
                    val b = newBand(sp, "pd", day, Math.abs(dp), pd, fq)
                    if (b > 0) {
                        val sb = StringBuilder("Passou de ")
                        sb.append(String.format(BR, "%.0f", pd)).append("% no dia. ")
                        if (todayN >= 2 && bestT != worstT) {
                            sb.append(extremes(bestT, bestP, worstT, worstP))
                        }
                        sb.append("As cotações chegam com cerca de 15 min de atraso.")
                        post(ctx, 4, "Carteira " + (if (dp > 0) "em alta: " else "em queda: ") + pct(dp) + " hoje", sb.toString().trim())
                        sp.edit().putString("pd", day + ":" + b).apply()
                        capUse(sp, day)
                    }
                }
            }
            if (hits.isNotEmpty() && capLeft(sp, day, cap)) {
                if (hits.size == 1) post(ctx, 5, oneTitle(hits[0], "", " hoje"), oneBody(hits[0], ". Cotação com cerca de 15 min de atraso."))
                else post(ctx, 5, hits.size.toString() + " ativos da carteira mexendo muito", "Passaram de " + String.format(BR, "%.0f", ad) + "% no dia: " + listText(hits))
                for (h in hits) sp.edit().putString(h.key, day + ":" + h.band).apply()
                capUse(sp, day)
            }
        }

        // favoritos (que nao estao na carteira)
        val fav = root.optJSONArray("f")
        if (fv > 0 && fav != null && fav.length() > 0) {
            val hits = ArrayList<Hit>()
            val n = Math.min(fav.length(), 25)
            for (i in 0 until n) {
                val tk = fav.optString(i, "")
                if (tk.isEmpty()) continue
                val q = quote(tk) ?: continue
                if (!fresh(tk, q, now)) continue
                val d = (q.p / q.prev - 1) * 100
                val b = newBand(sp, "fv_" + tk, day, Math.abs(d), fv, fq)
                if (b > 0) hits.add(Hit(tk, d, "fv_" + tk, b, q.p))
            }
            if (hits.isNotEmpty() && capLeft(sp, day, cap)) {
                if (hits.size == 1) post(ctx, 6, oneTitle(hits[0], "Favorito ", " hoje"), oneBody(hits[0], ". Cotação com cerca de 15 min de atraso."))
                else post(ctx, 6, hits.size.toString() + " favoritos mexendo muito", "Passaram de " + String.format(BR, "%.0f", fv) + "% no dia: " + listText(hits))
                for (h in hits) sp.edit().putString(h.key, day + ":" + h.band).apply()
                capUse(sp, day)
            }
        }

        // cripto: variacao de 24 h (Binance)
        val coins = root.optJSONArray("c")
        if (cr > 0 && coins != null && coins.length() > 0) {
            val hits = ArrayList<Hit>()
            val n = Math.min(coins.length(), 15)
            for (i in 0 until n) {
                val c = coins.optString(i, "")
                if (c.isEmpty()) continue
                val cq = fetchCripto(c) ?: continue
                val d = cq.pct
                try { Thread.sleep(120) } catch (e: Exception) { }
                val b = newBand(sp, "cr_" + c, day, Math.abs(d), cr, fq)
                if (b > 0) hits.add(Hit(c, d, "cr_" + c, b, cq.px, cq.cur))
            }
            if (hits.isNotEmpty() && capLeft(sp, day, cap)) {
                if (hits.size == 1) post(ctx, 7, oneTitle(hits[0], "", " em 24 h"), oneBody(hits[0], ""))
                else post(ctx, 7, hits.size.toString() + " moedas mexendo muito", "Passaram de " + String.format(BR, "%.0f", cr) + "% em 24 horas: " + listText(hits))
                for (h in hits) sp.edit().putString(h.key, day + ":" + h.band).apply()
                capUse(sp, day)
            }
        }
    }

    /* 4.3: o par em reais (BONKBRL, NEIROBRL...) pode estar parado na Binance e dar uma variacao falsa (ex.: -40%).
       Mesma regra das telas do app: usa o par em reais so se ele tem negocios (30+ em 24 h) e o preco fica a ate 5% do par em USDT x dolar;
       senao usa o par em USDT, convertido para reais e com a variacao do dolar. */
    private class TK(val c: Double, val p: Double, val n: Long)
    private fun tick24(sym: String): TK? {
        for (host in arrayOf("https://data-api.binance.vision", "https://api.binance.com")) {
            val v = try { fetchTick(host, sym) } catch (e: Exception) { null }
            if (v != null) return v
        }
        return null
    }
    private fun fetchCripto(coin: String): CQ? {
        val b = tick24(coin + "BRL")
        if (coin == "USDT") return if (b != null) CQ(b.c, b.p, "R$") else null
        val u = tick24(coin + "USDT") ?: return if (b != null) CQ(b.c, b.p, "R$") else null
        val fx = tick24("USDTBRL")
        if (fx == null || !(fx.p > 0) || !(u.p > 0)) return if (b != null) CQ(b.c, b.p, "R$") else CQ(u.c, u.p, "US$")
        val pu = u.p * fx.p
        val cu = ((1 + u.c / 100) * (1 + fx.c / 100) - 1) * 100
        val brlOk = b != null && b.n >= 30 && b.p > 0 && Math.abs(b.p / pu - 1) <= 0.05 && Math.abs(b.c - cu) <= 5.0
        return if (brlOk) CQ(b!!.c, b.p, "R$") else CQ(cu, pu, "R$")
    }

    private fun fetchTick(host: String, sym: String): TK? {
        val u = URL(host + "/api/v3/ticker/24hr?symbol=" + URLEncoder.encode(sym, "UTF-8"))
        val c = u.openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 10000
            c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "CarteiraApp/1.0")
            if (c.responseCode !in 200..299) return null
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val o = JSONObject(body)
            val v = o.optDouble("priceChangePercent", Double.NaN)
            val p = o.optString("lastPrice", "").toDoubleOrNull() ?: 0.0
            val n = o.optLong("count", 0L)
            return if (v.isNaN()) null else TK(v, p, n)
        } finally {
            c.disconnect()
        }
    }

    private fun fetchBinance(host: String, sym: String): Pair<Double, Double>? {
        val u = URL(host + "/api/v3/ticker/24hr?symbol=" + URLEncoder.encode(sym, "UTF-8"))
        val c = u.openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 10000
            c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "CarteiraApp/1.0")
            if (c.responseCode !in 200..299) return null
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val o = JSONObject(body)
            val v = o.optDouble("priceChangePercent", Double.NaN)
            val p = o.optString("lastPrice", "").toDoubleOrNull() ?: 0.0
            return if (v.isNaN()) null else Pair(v, p)
        } finally {
            c.disconnect()
        }
    }

    private fun pct(v: Double): String = String.format(BR, "%+.2f%%", v)

    /** 4.4: feriados da B3 para qualquer ano (fixos + Carnaval, Sexta-feira Santa e Corpus Christi pela Pascoa). Feriado nos EUA nao fecha a B3. */
    private fun b3Hol(c: Calendar): Boolean {
        val y = c.get(Calendar.YEAR)
        val m = c.get(Calendar.MONTH) + 1
        val d = c.get(Calendar.DAY_OF_MONTH)
        val fixed = arrayOf(101, 421, 501, 907, 1012, 1102, 1115, 1120, 1224, 1225, 1231)
        if (fixed.contains(m * 100 + d)) return true
        val a = y % 19; val b = y / 100; val cc = y % 100; val dd = b / 4; val e = b % 4
        val f = (b + 8) / 25; val g = (b - f + 1) / 3; val h = (19 * a + b - dd - g + 15) % 30
        val i = cc / 4; val k = cc % 4; val l = (32 + 2 * e + 2 * i - h - k) % 7; val mm = (a + 11 * h + 22 * l) / 451
        val em = (h + l - 7 * mm + 114) / 31; val ed = ((h + l - 7 * mm + 114) % 31) + 1
        val easter = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        easter.clear(); easter.set(y, em - 1, ed, 12, 0, 0)
        val day = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        day.clear(); day.set(y, m - 1, d, 12, 0, 0)
        val diff = Math.round((day.timeInMillis - easter.timeInMillis) / 86400000.0).toInt()
        return diff == -48 || diff == -47 || diff == -2 || diff == 60
    }

    /** 4.4: maior alta e maior queda sem chamar alta de queda (quando todas sobem ou todas caem) */
    private fun extremes(bestT: String, bestP: Double, worstT: String, worstP: Double): String {
        if (bestP > 0 && worstP < 0) return "Maior alta: " + bestT + " " + pct(bestP) + ". Maior queda: " + worstT + " " + pct(worstP) + ". "
        if (worstP >= 0) return "Nenhuma caiu. Maior alta: " + bestT + " " + pct(bestP) + "; menor: " + worstT + " " + pct(worstP) + ". "
        return "Nenhuma subiu. Maior queda: " + worstT + " " + pct(worstP) + "; menor: " + bestT + " " + pct(bestP) + ". "
    }

    private fun compose(snapJson: String, kind: String, now: Calendar, test: Boolean): Out {
        val snap = try { JSONObject(snapJson) } catch (e: Exception) { return Out.Closed }
        val key = snap.optString("k", "")
        val arr = snap.optJSONArray("p") ?: return Out.Closed
        if (arr.length() == 0) return Out.Closed
        var fetched = 0
        var todayN = 0
        var dayChg = 0.0
        var dayBase = 0.0
        var value = 0.0
        var cost = 0.0
        var bestT = ""
        var bestP = Double.NEGATIVE_INFINITY
        var worstT = ""
        var worstP = Double.POSITIVE_INFINITY
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            val tk = row.optString(0, "")
            val qty = row.optDouble(1, 0.0)
            val cst = row.optDouble(2, 0.0)
            if (tk.isEmpty() || !(qty > 0)) continue
            val q = try { fetch(tk, key) } catch (e: Exception) { null }
            if (i < arr.length() - 1) { try { Thread.sleep(150) } catch (e: Exception) { } }
            if (q == null) continue
            fetched++
            value += qty * q.p
            cost += cst
            if (test || fresh(tk, q, now)) {
                todayN++
                dayChg += qty * (q.p - q.prev)
                dayBase += qty * q.prev
                val d = (q.p / q.prev - 1) * 100
                if (d > bestP) { bestP = d; bestT = tk }
                if (d < worstP) { worstP = d; worstT = tk }
            }
        }
        if (fetched == 0) return Out.NoData
        if (todayN == 0 || !(dayBase > 0)) return Out.Closed
        val dayPct = dayChg / dayBase * 100
        val pick = now.get(Calendar.DAY_OF_YEAR)
        val tOpen = arrayOf("Bolsa (B3) abriu: carteira %s até agora", "Abertura da B3: sua carteira %s", "B3 começou o dia: carteira %s")
        val tClose = arrayOf("Bolsa (B3) fechou: carteira %s hoje", "Fechamento da B3: sua carteira %s", "B3 encerrou o dia: carteira %s", "Fim do pregão: sua carteira %s")
        val arrT = if (kind == "open") tOpen else tClose
        val title = String.format(BR, arrT[pick % arrT.size], pct(dayPct))
        val sb = StringBuilder()
        val ib = try { fetch("^BVSP", key) } catch (e: Exception) { null }
        if (ib != null && ib.prev > 0 && (test || fresh("^BVSP", ib, now))) {
            val ip = (ib.p / ib.prev - 1) * 100
            val dif = dayPct - ip
            sb.append("IBOV ").append(pct(ip)).append(": você ficou ")
                .append(String.format(BR, "%.2f", Math.abs(dif))).append(if (dif >= 0) " ponto percentual acima. " else " ponto percentual abaixo. ")
        }
        if (cost > 0) sb.append("Resultado total das posições: ").append(pct((value / cost - 1) * 100)).append(". ")
        if (todayN >= 2 && bestT.isNotEmpty() && worstT.isNotEmpty() && bestT != worstT) {
            sb.append(extremes(bestT, bestP, worstT, worstP))
        }
        if (todayN < arr.length()) sb.append("Contei ").append(todayN).append(" de ").append(arr.length()).append(" ativos. ")
        if (kind == "open") sb.append("Cotações com atraso de cerca de 15 min.")
        return Out.Ok(title, sb.toString().trim())
    }

    /** v4.0: resumo da cripto as 08h (madrugada) e as 21h (dia), todos os dias. Pesa cada moeda pelo valor em reais. */
    private fun cryptoDigest(ctx: Context, sp: SharedPreferences, snapJson: String, mins: Int, day: String) {
        val snap = try { JSONObject(snapJson) } catch (e: Exception) { return }
        val arr = snap.optJSONArray("cp") ?: return
        if (arr.length() == 0) return
        for (kind in arrayOf("c8", "c21")) {
            if (snap.optInt(kind, 0) <= 0) continue
            val from = if (kind == "c8") 8 * 60 else 21 * 60
            if (mins < from || mins > from + 100) continue
            if (sp.getString("done_" + kind, "") == day) continue
            var usdt = 0.0
            for (host in arrayOf("https://data-api.binance.vision", "https://api.binance.com")) {
                val v = try { fetchBinance(host, "USDTBRL") } catch (e: Exception) { null }
                if (v != null) { usdt = v.second; break }
            }
            var tot = 0.0
            var chg = 0.0
            var bestT = ""
            var bestP = Double.NEGATIVE_INFINITY
            var worstT = ""
            var worstP = Double.POSITIVE_INFINITY
            var btc = Double.NaN
            var n = 0
            for (i in 0 until arr.length()) {
                val row = arr.optJSONArray(i) ?: continue
                val coin = row.optString(0, "")
                val qty = row.optDouble(1, 0.0)
                if (coin.isEmpty() || !(qty > 0)) continue
                val q = fetchCripto(coin) ?: continue
                val px = if (q.cur == "US$") q.px * (if (usdt > 0) usdt else 5.4) else q.px
                val v = qty * px
                if (!(v > 0)) continue
                n++
                tot += v
                chg += v - v / (1 + q.pct / 100)
                if (q.pct > bestP) { bestP = q.pct; bestT = coin }
                if (q.pct < worstP) { worstP = q.pct; worstT = coin }
                if (coin == "BTC") btc = q.pct
            }
            if (n == 0 || !(tot > 0)) continue
            if (btc.isNaN()) { val b = fetchCripto("BTC"); if (b != null) btc = b.pct }
            val p = chg / (tot - chg) * 100
            val pick = Calendar.getInstance(SP).get(Calendar.DAY_OF_YEAR)
            val t8 = arrayOf("Cripto de madrugada: carteira %s em 24 h", "Bom dia! Sua cripto %s nas últimas 24 h", "Enquanto você dormia, a cripto %s")
            val t21 = arrayOf("Cripto hoje: carteira %s em 24 h", "Resumo da cripto: %s em 24 h", "Fim do dia na cripto: %s em 24 h")
            val arrT = if (kind == "c8") t8 else t21
            val title = String.format(BR, arrT[pick % arrT.size], pct(p))
            val sb = StringBuilder()
            if (!btc.isNaN()) sb.append("Bitcoin ").append(pct(btc)).append(". ")
            if (n >= 2 && bestT != worstT) sb.append(extremes(bestT, bestP, worstT, worstP).trim())
            post(ctx, if (kind == "c8") 8 else 9, title, sb.toString().trim())
            sp.edit().putString("done_" + kind, day).apply()
        }
    }

    private fun parseTime(o: JSONObject): Long {
        val v = o.opt("regularMarketTime") ?: return 0L
        return try {
            when (v) {
                is Number -> { val l = v.toLong(); if (l < 100000000000L) l * 1000 else l }
                is String -> try { java.time.Instant.parse(v).toEpochMilli() } catch (e: Exception) { java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli() }
                else -> 0L
            }
        } catch (e: Exception) {
            0L
        }
    }

    /** v4.5: igual ao app. Primeiro o Yahoo (gratis, sem chave, ~15 min de atraso); a brapi so se ele falhar. */
    private fun fetch(tk: String, key: String): Quote? =
        (try { fetchYahoo(tk) } catch (e: Exception) { null }) ?: fetchBrapi(tk, key)

    private fun fetchYahoo(tk: String): Quote? {
        val sym = if (tk.startsWith("^")) tk else "$tk.SA"
        for (host in arrayOf("query1", "query2")) {
            val u = URL("https://" + host + ".finance.yahoo.com/v8/finance/chart/" + URLEncoder.encode(sym, "UTF-8") + "?range=1d&interval=1d")
            val c = u.openConnection() as HttpURLConnection
            try {
                c.requestMethod = "GET"
                c.connectTimeout = 10000
                c.readTimeout = 15000
                c.setRequestProperty("Accept", "application/json")
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
                val code = c.responseCode
                if (code == 404) return null
                if (code !in 200..299) continue
                val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val m = JSONObject(body).optJSONObject("chart")?.optJSONArray("result")?.optJSONObject(0)?.optJSONObject("meta") ?: continue
                val p = m.optDouble("regularMarketPrice", 0.0)
                var prev = m.optDouble("chartPreviousClose", 0.0)
                if (!(prev > 0)) prev = m.optDouble("previousClose", 0.0)
                if (!(p > 0) || !(prev > 0)) continue
                return Quote(p, prev, parseTime(m))
            } catch (e: Exception) {
                // tenta o outro endereco
            } finally {
                c.disconnect()
            }
        }
        return null
    }

    private fun fetchBrapi(tk: String, key: String): Quote? {
        val q = if (key.isNotEmpty()) "?token=" + URLEncoder.encode(key, "UTF-8") else ""
        val u = URL("https://brapi.dev/api/quote/" + URLEncoder.encode(tk, "UTF-8") + q)
        val c = u.openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 10000
            c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "CarteiraApp/1.0")
            if (c.responseCode !in 200..299) return null
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val r = JSONObject(body).optJSONArray("results")?.optJSONObject(0) ?: return null
            val p = r.optDouble("regularMarketPrice", 0.0)
            var prev = r.optDouble("regularMarketPreviousClose", 0.0)
            if (!(prev > 0)) {
                val chg = r.optDouble("regularMarketChangePercent", Double.NaN)
                if (!chg.isNaN() && p > 0) prev = p / (1 + chg / 100)
            }
            if (!(p > 0) || !(prev > 0)) return null
            return Quote(p, prev, parseTime(r))
        } finally {
            c.disconnect()
        }
    }

    @SuppressLint("MissingPermission")
    private fun post(ctx: Context, id: Int, title: String, body: String) {
        if (!allowed(ctx)) return
        ensureChannel(ctx)
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_stox)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (e: SecurityException) {
            // sem permissao de notificacoes: nada a fazer
        }
    }
}

/** Trabalho periodico (15 min) que chama Notify.tick; o teste chama uma vez com test=true. */
class NotifWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        try {
            Notify.tick(applicationContext, inputData.getBoolean("test", false))
        } catch (e: Exception) {
            // nao deixa o trabalho falhar por um erro de rede ou de formato
        }
        return Result.success()
    }
}

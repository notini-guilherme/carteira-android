package br.app.carteira

import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import org.json.JSONArray
import org.json.JSONObject

/**
 * v4.5: assinatura do STOX3 pela Google Play (window.AndroidStore).
 * So a versao da loja (BuildConfig.PLAY) usa isto. No APK baixado pelo link nada e ligado: o app continua completo.
 * O preco e o nome dos planos vem da Play Console; aqui fica so o codigo da assinatura (SUB) e os dois planos (mensal e anual).
 * O resultado volta para a pagina em window.__store(json).
 */
class StoreBridge(private val act: MainActivity) {

    private var client: BillingClient? = null
    private var product: ProductDetails? = null
    private var connecting = false
    private val waiting = ArrayList<() -> Unit>()

    /** true so no app instalado pela Google Play. */
    @JavascriptInterface
    fun isStore(): Boolean = BuildConfig.PLAY

    /** Confere os planos a venda e se a pessoa ja assina. Pode ser chamado quantas vezes precisar. */
    @JavascriptInterface
    fun refresh() {
        if (!BuildConfig.PLAY) return
        act.runOnUiThread { connect { queryAll() } }
    }

    /** Abre a tela de pagamento da Google Play. plan = "mensal" ou "anual". */
    @JavascriptInterface
    fun buy(plan: String) {
        if (!BuildConfig.PLAY) return
        act.runOnUiThread {
            connect {
                val p = product
                // com teste gratis cadastrado na Play Console, a oferta do teste vem primeiro para quem tem direito
                val offers = p?.subscriptionOfferDetails?.filter { it.basePlanId == plan }
                val offer = offers?.firstOrNull { it.offerId != null } ?: offers?.firstOrNull()
                if (p == null || offer == null) {
                    send(JSONObject().put("ev", "erro").put("msg", "A Google Play ainda não mostrou os planos. Confira a internet e tente de novo."))
                    return@connect
                }
                val one = BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(p)
                    .setOfferToken(offer.offerToken)
                    .build()
                client?.launchBillingFlow(act, BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(one)).build())
            }
        }
    }

    /** Tela da Google Play onde a pessoa troca de plano ou cancela a assinatura. */
    @JavascriptInterface
    fun manage() {
        act.runOnUiThread {
            try {
                act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/account/subscriptions?sku=$SUB&package=${act.packageName}")))
            } catch (e: Exception) {
                // sem a Play Store no celular: nada a abrir
            }
        }
    }

    private fun connect(ready: () -> Unit) {
        val c = client ?: BillingClient.newBuilder(act.applicationContext)
            .setListener { r, list ->
                if (r.responseCode == BillingClient.BillingResponseCode.OK && list != null) {
                    list.forEach { acknowledge(it) }
                    queryPurchases()
                } else if (r.responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
                    send(JSONObject().put("ev", "cancelou"))
                } else {
                    send(JSONObject().put("ev", "erro").put("msg", "A Google Play não concluiu o pagamento. Nada foi cobrado."))
                }
            }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .build().also { client = it }
        if (c.isReady) { ready(); return }
        waiting.add(ready)
        if (connecting) return
        connecting = true
        c.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(r: BillingResult) {
                connecting = false
                act.runOnUiThread {
                    val todo = ArrayList(waiting)
                    waiting.clear()
                    if (r.responseCode == BillingClient.BillingResponseCode.OK) todo.forEach { it() }
                    else send(JSONObject().put("ev", "semloja"))
                }
            }

            override fun onBillingServiceDisconnected() {
                connecting = false
            }
        })
    }

    private fun queryAll() {
        val c = client ?: return
        val q = QueryProductDetailsParams.newBuilder().setProductList(
            listOf(QueryProductDetailsParams.Product.newBuilder().setProductId(SUB).setProductType(BillingClient.ProductType.SUBS).build())
        ).build()
        c.queryProductDetailsAsync(q) { r, res ->
            if (r.responseCode == BillingClient.BillingResponseCode.OK) {
                product = res.productDetailsList.firstOrNull()
                val plans = JSONArray()
                product?.subscriptionOfferDetails?.forEach { o ->
                    val ph = o.pricingPhases.pricingPhaseList
                    val full = ph.lastOrNull() ?: return@forEach
                    val free = ph.firstOrNull { it.priceAmountMicros == 0L }
                    plans.put(
                        JSONObject().put("id", o.basePlanId).put("preco", full.formattedPrice).put("micros", full.priceAmountMicros)
                            .put("periodo", full.billingPeriod).put("teste", free?.billingPeriod ?: "")
                    )
                }
                send(JSONObject().put("ev", "planos").put("planos", plans))
            }
            queryPurchases()
        }
    }

    private fun queryPurchases() {
        val c = client ?: return
        c.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()) { r, list ->
            if (r.responseCode != BillingClient.BillingResponseCode.OK) return@queryPurchasesAsync
            val own = list.filter { it.products.contains(SUB) }
            own.forEach { acknowledge(it) }
            val paid = own.any { it.purchaseState == Purchase.PurchaseState.PURCHASED }
            val pend = own.any { it.purchaseState == Purchase.PurchaseState.PENDING }
            send(JSONObject().put("ev", "assinatura").put("ativa", paid).put("pendente", pend && !paid))
        }
    }

    /** Toda compra precisa ser confirmada em ate 3 dias, senao a Google devolve o dinheiro sozinha. */
    private fun acknowledge(p: Purchase) {
        if (p.purchaseState != Purchase.PurchaseState.PURCHASED || p.isAcknowledged) return
        client?.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) { }
    }

    private fun send(o: JSONObject) {
        act.runJs("window.__store&&window.__store(" + o.toString() + ")")
    }

    companion object {
        const val SUB = "stox3_completo"
    }
}

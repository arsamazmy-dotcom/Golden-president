package ir.arsam.goldenpresident

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.yandex.mobile.ads.common.AdError
import com.yandex.mobile.ads.common.AdRequest
import com.yandex.mobile.ads.common.AdRequestError
import com.yandex.mobile.ads.common.ImpressionData
import com.yandex.mobile.ads.common.YandexAds
import com.yandex.mobile.ads.interstitial.InterstitialAd
import com.yandex.mobile.ads.interstitial.InterstitialAdEventListener
import com.yandex.mobile.ads.interstitial.InterstitialAdLoader
import com.yandex.mobile.ads.interstitial.InterstitialAdLoadListener
import com.yandex.mobile.ads.rewarded.Reward
import com.yandex.mobile.ads.rewarded.RewardedAd
import com.yandex.mobile.ads.rewarded.RewardedAdEventListener
import com.yandex.mobile.ads.rewarded.RewardedAdLoader
import com.yandex.mobile.ads.rewarded.RewardedAdLoadListener
import ir.myket.billingclient.IabHelper
import ir.myket.billingclient.util.IabResult
import ir.myket.billingclient.util.Inventory
import ir.myket.billingclient.util.Purchase
import org.json.JSONObject
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.UUID

class MainActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "GoldenPresidentBilling"
        private const val GAME_URL = "file:///android_asset/game.html"
        private const val PREFS_BILLING = "gp_myket_billing_v2"
        private const val KEY_OWNED_PRODUCTS = "owned_products"
        private const val KEY_NO_ADS = "no_ads"
        private const val RECORD_PREFIX = "purchase_record_"
    }

    private lateinit var webView: WebView
    private lateinit var billingPrefs: android.content.SharedPreferences

    private var billing: IabHelper? = null
    private var billingReady = false
    private var billingResolved = false
    private var billingError: String? = null
    private var pageReady = false
    private var noAds = false
    private var purchaseInProgress = false
    private var activePurchaseSku: String? = null
    private var inventoryQueryInProgress = false
    private var restoreAgain = false
    private var restoreFailureRequested = false
    private var consumeInProgress = false
    private var adsInitialized = false

    private val mainHandler = Handler(Looper.getMainLooper())
    // Registered v134 Myket SKUs plus compatibility with the earlier v141 catalog.
    // Gold packs and the 30-day VIP pass are consumable; visual bundles are permanent.
    private val consumables = setOf(
        "gold_500", "gold_1200", "gold_3000", "gold_7000", "vip_monthly",
        "gp_capital_50k", "gp_capital_180k", "gp_capital_400k"
    )
    private val nonConsumables = setOf(
        "industrial_pack", "economic_pack", "infrastructure_pack", "research_pack", "presidential_pack",
        "gp_no_ads", "gp_premium"
    )
    private val allProducts = ArrayList<String>().apply {
        addAll(consumables)
        addAll(nonConsumables)
    }
    private val consumeQueue = ArrayDeque<Purchase>()
    private val queuedConsumeTokens = mutableSetOf<String>()

    private var interstitialLoader: InterstitialAdLoader? = null
    private var interstitialAd: InterstitialAd? = null
    private var rewardedLoader: RewardedAdLoader? = null
    private var rewardedAd: RewardedAd? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        billingPrefs = getSharedPreferences(PREFS_BILLING, MODE_PRIVATE)
        noAds = billingPrefs.getBoolean(KEY_NO_ADS, false)
        setupWebView()
        setupBilling()
        setupAds()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = false
        webView.settings.allowFileAccessFromFileURLs = false
        webView.settings.allowUniversalAccessFromFileURLs = false
        webView.settings.javaScriptCanOpenWindowsAutomatically = false
        webView.settings.setSupportMultipleWindows(false)
        webView.settings.setSupportZoom(false)
        webView.settings.mediaPlaybackRequiresUserGesture = false

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                pageReady = false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (url != GAME_URL) return
                pageReady = true
                callJs("window.onMyketBillingState && window.onMyketBillingState(" +
                    billingReady.toString() + ", " + quote(billingError) + ")")
                deliverOwnedProducts()
                deliverPendingPurchases()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return url != GAME_URL
            }
        }

        val bridge = MyketBridge()
        webView.addJavascriptInterface(bridge, "MyketBridge")
        webView.addJavascriptInterface(bridge, "Android")
        setContentView(webView)
        webView.loadUrl(GAME_URL)
    }

    private fun setupBilling() {
        val helper = IabHelper(this, BuildConfig.MYKET_PUBLIC_KEY)
        billing = helper
        helper.enableDebugLogging(BuildConfig.DEBUG)
        helper.startSetup(object : IabHelper.OnIabSetupFinishedListener {
            override fun onIabSetupFinished(result: IabResult) {
                if (isFinishing || isDestroyed) return
                if (result.isFailure) {
                    billingReady = false
                    billingResolved = true
                    billingError = result.message
                    callJs("window.onMyketBillingState && window.onMyketBillingState(false, " +
                        quote(result.message) + ")")
                    maybeLoadAds()
                    return
                }

                billingReady = true
                billingError = null
                callJs("window.onMyketBillingState && window.onMyketBillingState(true, '')")
                restorePurchases(false)
            }
        })
    }

    private fun restorePurchases(notifyFailure: Boolean) {
        val helper = billing
        if (!billingReady || helper == null) {
            if (notifyFailure) callJs("window.onMyketPurchaseFailed(" +
                quote(billingError ?: "سرویس پرداخت مایکت هنوز آماده نیست") + ")")
            return
        }

        if (inventoryQueryInProgress) {
            restoreAgain = true
            restoreFailureRequested = restoreFailureRequested || notifyFailure
            return
        }

        inventoryQueryInProgress = true
        // The store displays catalog prices locally; restore only needs owned purchases.
        // Skipping getSkuDetails avoids an unnecessary Myket API request during startup/restore.
        helper.queryInventoryAsync(false, arrayListOf<String>(),
            object : IabHelper.QueryInventoryFinishedListener {
                override fun onQueryInventoryFinished(result: IabResult, inventory: Inventory) {
                    inventoryQueryInProgress = false
                    billingResolved = true

                    if (result.isFailure || inventory == null) {
                        billingError = result.message
                        Log.e(TAG, "Myket inventory query failed (response=${result.response}): ${result.message}")
                        if (notifyFailure) {
                            callJs("window.onMyketPurchaseFailed(" + quote(result.message) + ")")
                        }
                    } else {
                        billingError = null

                        for (sku in nonConsumables) {
                            val purchase = inventory.getPurchase(sku)
                            if (purchase != null && isValidPurchase(purchase, sku)) {
                                rememberOwnedProduct(sku)
                                if (sku == "gp_no_ads" || sku == "gp_premium") setNoAds(true)
                            }
                        }

                        for (sku in consumables) {
                            val purchase = inventory.getPurchase(sku)
                            if (purchase != null && isValidPurchase(purchase, sku)) {
                                if (ensurePurchaseRecord(purchase) != null) {
                                    enqueueConsumption(purchase)
                                } else {
                                    Log.e(TAG, "Could not persist pending purchase: " + sku)
                                }
                            }
                        }

                        deliverOwnedProducts()
                        deliverPendingPurchases()
                        processNextConsumption()
                        if (notifyFailure) {
                            callJs("window.onMyketRestoreCompleted && window.onMyketRestoreCompleted()")
                        }
                    }

                    maybeLoadAds()
                    if (restoreAgain) {
                        val shouldNotify = restoreFailureRequested
                        restoreAgain = false
                        restoreFailureRequested = false
                        mainHandler.post { restorePurchases(shouldNotify) }
                    }
                }
            })
    }

    private val purchaseListener = object : IabHelper.OnIabPurchaseFinishedListener {
        override fun onIabPurchaseFinished(result: IabResult, purchase: Purchase?) {
            purchaseInProgress = false
            val requestedSku = activePurchaseSku
            activePurchaseSku = null

            if (result.isFailure || purchase == null) {
                Log.e(TAG, "Myket purchase failed for SKU=${requestedSku} response=${result.response}: ${result.message}")
                if (!requestedSku.isNullOrBlank()) {
                    billingPrefs.edit().remove(payloadKey(requestedSku)).apply()
                }
                callJs("window.onMyketPurchaseFailed(" + quote(result.message) + ")")
                if (result.response == 7) restorePurchases(false)
                return
            }

            val sku = purchase.getSku()
            val expectedPayload = requestedSku?.let { billingPrefs.getString(payloadKey(it), null) }
            val actualPayload = purchase.getDeveloperPayload()

            if (requestedSku.isNullOrBlank() || sku != requestedSku ||
                expectedPayload.isNullOrBlank() || expectedPayload != actualPayload ||
                !isValidPurchase(purchase, requestedSku)
            ) {
                if (!requestedSku.isNullOrBlank()) {
                    billingPrefs.edit().remove(payloadKey(requestedSku)).apply()
                }
                callJs("window.onMyketPurchaseFailed(" +
                    quote("تأیید هویت رسید خرید ناموفق بود") + ")")
                Log.e(TAG, "Purchase receipt validation failed for SKU " + sku)
                return
            }

            billingPrefs.edit().remove(payloadKey(requestedSku)).commit()
            if (sku == "gp_no_ads" || sku == "gp_premium") {
                rememberOwnedProduct(sku)
                setNoAds(true)
            }

            val record = ensurePurchaseRecord(purchase)
            if (record == null) {
                callJs("window.onMyketPurchaseFailed(" +
                    quote("ذخیره امن رسید خرید ناموفق بود؛ با پشتیبانی تماس بگیرید") + ")")
                return
            }

            if (consumables.contains(sku)) enqueueConsumption(purchase)
            deliverPendingPurchases()
            processNextConsumption()
        }
    }

    private fun isValidPurchase(purchase: Purchase, expectedSku: String? = null): Boolean {
        val sku = purchase.getSku()
        val token = purchase.getToken()
        return sku in allProducts &&
            (expectedSku == null || sku == expectedSku) &&
            purchase.getPackageName() == packageName &&
            purchase.getPurchaseState() == 0 &&
            !token.isNullOrBlank() &&
            token.length <= 4096 &&
            purchase.getItemType() == IabHelper.ITEM_TYPE_INAPP
    }

    private fun ensurePurchaseRecord(purchase: Purchase): JSONObject? {
        val token = purchase.getToken()
        if (token.isNullOrBlank()) return null
        val key = recordKey(token)
        val existing = billingPrefs.getString(key, null)
        if (!existing.isNullOrBlank()) {
            return try { JSONObject(existing) } catch (_: Exception) { null }
        }

        val sku = purchase.getSku()
        val record = JSONObject()
            .put("sku", sku)
            .put("token", token)
            .put("orderId", purchase.getOrderId() ?: "")
            .put("deliveryAck", false)
            .put("consumed", !consumables.contains(sku))
            .put("createdAt", System.currentTimeMillis())

        return if (billingPrefs.edit().putString(key, record.toString()).commit()) record else null
    }

    private fun purchaseRecord(token: String): JSONObject? {
        val raw = billingPrefs.getString(recordKey(token), null) ?: return null
        return try { JSONObject(raw) } catch (_: Exception) { null }
    }

    private fun updatePurchaseRecord(token: String, mutate: (JSONObject) -> Unit) {
        val key = recordKey(token)
        val record = purchaseRecord(token) ?: return
        try {
            mutate(record)
            if (record.optBoolean("deliveryAck", false) && record.optBoolean("consumed", false)) {
                billingPrefs.edit().remove(key).commit()
            } else {
                billingPrefs.edit().putString(key, record.toString()).commit()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not update purchase ledger", e)
        }
    }

    private fun acknowledgeDelivery(token: String) {
        if (token.isBlank() || token.length > 4096) return
        updatePurchaseRecord(token) { it.put("deliveryAck", true) }
    }

    private fun markConsumed(token: String) {
        updatePurchaseRecord(token) { it.put("consumed", true) }
    }

    private fun pendingDeliveryRecords(): List<JSONObject> {
        val records = ArrayList<JSONObject>()
        for ((key, value) in billingPrefs.all) {
            if (!key.startsWith(RECORD_PREFIX) || value !is String) continue
            try {
                val record = JSONObject(value)
                if (!record.optBoolean("deliveryAck", false)) records.add(record)
            } catch (e: Exception) {
                Log.w(TAG, "Ignoring malformed purchase ledger entry", e)
            }
        }
        return records
    }

    private fun deliverPendingPurchases() {
        if (!pageReady) return
        for (record in pendingDeliveryRecords()) {
            val sku = record.optString("sku")
            val token = record.optString("token")
            val orderId = record.optString("orderId")
            if (sku !in allProducts || token.isBlank()) continue
            callJs("window.onMyketPurchaseSuccess && window.onMyketPurchaseSuccess(" +
                quote(sku) + ", " + quote(token) + ", " + quote(orderId) + ")")
        }
    }

    private fun rememberOwnedProduct(sku: String) {
        val owned = billingPrefs.getStringSet(KEY_OWNED_PRODUCTS, emptySet())?.toMutableSet()
            ?: mutableSetOf()
        if (owned.add(sku)) {
            billingPrefs.edit().putStringSet(KEY_OWNED_PRODUCTS, owned).commit()
        }
    }

    private fun deliverOwnedProducts() {
        if (!pageReady) return
        val owned = billingPrefs.getStringSet(KEY_OWNED_PRODUCTS, emptySet()) ?: emptySet()
        for (sku in owned) {
            if (sku in nonConsumables) {
                callJs("window.onMyketPurchaseRestored && window.onMyketPurchaseRestored(" +
                    quote(sku) + ")")
            }
        }
    }

    private fun enqueueConsumption(purchase: Purchase) {
        val token = purchase.getToken()
        if (token.isNullOrBlank() || !consumables.contains(purchase.getSku())) return
        val record = ensurePurchaseRecord(purchase) ?: return
        if (record.optBoolean("consumed", false)) return
        if (queuedConsumeTokens.add(token)) consumeQueue.addLast(purchase)
    }

    private fun processNextConsumption() {
        if (consumeInProgress || consumeQueue.isEmpty()) return
        val helper = billing ?: return
        val purchase = consumeQueue.removeFirst()
        val token = purchase.getToken()
        if (token.isNullOrBlank()) {
            processNextConsumption()
            return
        }
        val record = purchaseRecord(token)
        if (record == null || record.optBoolean("consumed", false)) {
            queuedConsumeTokens.remove(token)
            processNextConsumption()
            return
        }

        consumeInProgress = true
        helper.consumeAsync(purchase, object : IabHelper.OnConsumeFinishedListener {
            override fun onConsumeFinished(consumedPurchase: Purchase, result: IabResult) {
                consumeInProgress = false
                queuedConsumeTokens.remove(token)
                if (result.isSuccess) {
                    markConsumed(token)
                    Log.i(TAG, "Consumable purchase acknowledged by Myket: " + consumedPurchase.getSku())
                } else {
                    Log.e(TAG, "Myket consume failed for " + consumedPurchase.getSku() + ": " + result)
                    if (result.response == 8) markConsumed(token)
                    else mainHandler.postDelayed({
                        if (billingReady && !isFinishing) restorePurchases(false)
                    }, 8000)
                }
                processNextConsumption()
            }
        })
    }

    private fun newDeveloperPayload(): String {
        return UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "")
    }

    private fun payloadKey(sku: String) = "pending_payload_" + sku

    private fun recordKey(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return RECORD_PREFIX + digest.joinToString("") { "%02x".format(it) }
    }

    private fun setNoAds(value: Boolean) {
        noAds = value
        billingPrefs.edit().putBoolean(KEY_NO_ADS, value).commit()
        if (value) {
            interstitialAd?.setAdEventListener(null)
            rewardedAd?.setAdEventListener(null)
            interstitialAd = null
            rewardedAd = null
        } else {
            maybeLoadAds()
        }
    }

    private fun setupAds() {
        YandexAds.initialize(this) {
            runOnUiThread {
                adsInitialized = true
                maybeLoadAds()
            }
        }
    }

    private fun maybeLoadAds() {
        if (!adsInitialized || !billingResolved || noAds || isFinishing) return
        if (interstitialLoader == null) {
            interstitialLoader = InterstitialAdLoader(this)
            loadInterstitial()
        }
        if (rewardedLoader == null) {
            rewardedLoader = RewardedAdLoader(this)
            loadRewarded()
        }
    }

    private fun loadInterstitial() {
        if (noAds) return
        interstitialLoader?.loadAd(
            AdRequest.Builder(BuildConfig.INTERSTITIAL_AD_UNIT_ID).build(),
            object : InterstitialAdLoadListener {
                override fun onAdLoaded(ad: InterstitialAd) {
                    interstitialAd = ad
                }

                override fun onAdFailedToLoad(error: AdRequestError) {
                    interstitialAd = null
                    Log.w(TAG, "Interstitial ad failed to load: " + error.description)
                }
            }
        )
    }

    private fun loadRewarded() {
        if (noAds) return
        rewardedLoader?.loadAd(
            AdRequest.Builder(BuildConfig.REWARDED_AD_UNIT_ID).build(),
            object : RewardedAdLoadListener {
                override fun onAdLoaded(ad: RewardedAd) {
                    rewardedAd = ad
                }

                override fun onAdFailedToLoad(error: AdRequestError) {
                    rewardedAd = null
                    Log.w(TAG, "Rewarded ad failed to load: " + error.description)
                }
            }
        )
    }

    private fun showInterstitial() {
        if (noAds) return
        val ad = interstitialAd ?: run {
            loadInterstitial()
            return
        }
        ad.setAdEventListener(object : InterstitialAdEventListener {
            override fun onAdShown() = Unit
            override fun onAdFailedToShow(error: AdError) {
                interstitialAd?.setAdEventListener(null)
                interstitialAd = null
                loadInterstitial()
            }
            override fun onAdDismissed() {
                interstitialAd?.setAdEventListener(null)
                interstitialAd = null
                loadInterstitial()
            }
            override fun onAdClicked() = Unit
            override fun onAdImpression(impressionData: ImpressionData?) = Unit
        })
        ad.show(this)
    }

    private fun showRewarded() {
        if (noAds) {
            callJs("window.onMyketRewardedFailed && window.onMyketRewardedFailed()")
            return
        }
        val ad = rewardedAd ?: run {
            callJs("window.onMyketRewardedFailed && window.onMyketRewardedFailed()")
            loadRewarded()
            return
        }
        ad.setAdEventListener(object : RewardedAdEventListener {
            override fun onAdShown() = Unit
            override fun onAdFailedToShow(error: AdError) {
                rewardedAd?.setAdEventListener(null)
                rewardedAd = null
                loadRewarded()
                callJs("window.onMyketRewardedFailed && window.onMyketRewardedFailed()")
            }
            override fun onAdDismissed() {
                rewardedAd?.setAdEventListener(null)
                rewardedAd = null
                loadRewarded()
            }
            override fun onAdClicked() = Unit
            override fun onAdImpression(impressionData: ImpressionData?) = Unit
            override fun onRewarded(reward: Reward) {
                callJs("window.onMyketRewardedCompleted && window.onMyketRewardedCompleted()")
            }
        })
        ad.show(this)
    }

    private fun callJs(js: String) {
        runOnUiThread {
            if (::webView.isInitialized && pageReady && !isFinishing) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun quote(value: String?): String = JSONObject.quote(value ?: "")

    inner class MyketBridge {
        @JavascriptInterface
        fun purchase(productId: String) {
            runOnUiThread {
                if (productId !in allProducts) {
                    callJs("window.onMyketPurchaseFailed(" + quote("شناسه محصول معتبر نیست") + ")")
                    return@runOnUiThread
                }
                val helper = billing
                if (!billingReady || helper == null) {
                    callJs("window.onMyketPurchaseFailed(" +
                        quote(billingError ?: "سرویس پرداخت مایکت آماده نیست") + ")")
                    return@runOnUiThread
                }
                if (purchaseInProgress) {
                    callJs("window.onMyketPurchaseFailed(" + quote("یک خرید در حال انجام است") + ")")
                    return@runOnUiThread
                }
                if (productId in nonConsumables &&
                    billingPrefs.getStringSet(KEY_OWNED_PRODUCTS, emptySet())?.contains(productId) == true
                ) {
                    callJs("window.onMyketPurchaseRestored(" + quote(productId) + ")")
                    callJs("window.onMyketPurchaseFailed(" + quote("این محصول قبلاً خریداری شده است") + ")")
                    return@runOnUiThread
                }

                val payload = newDeveloperPayload()
                if (!billingPrefs.edit().putString(payloadKey(productId), payload).commit()) {
                    callJs("window.onMyketPurchaseFailed(" + quote("ذخیره امن سفارش ناموفق بود") + ")")
                    return@runOnUiThread
                }

                purchaseInProgress = true
                activePurchaseSku = productId
                try {
                    helper.launchPurchaseFlow(this@MainActivity, productId, purchaseListener, payload)
                } catch (e: Exception) {
                    purchaseInProgress = false
                    activePurchaseSku = null
                    billingPrefs.edit().remove(payloadKey(productId)).apply()
                    callJs("window.onMyketPurchaseFailed(" +
                        quote(e.message ?: "شروع پرداخت ناموفق بود") + ")")
                    Log.e(TAG, "Could not launch Myket purchase flow", e)
                }
            }
        }

        @JavascriptInterface
        fun restore() {
            runOnUiThread { restorePurchases(true) }
        }

        @JavascriptInterface
        fun acknowledgeDelivery(token: String) {
            if (token.isBlank() || token.length > 4096) return
            runOnUiThread { this@MainActivity.acknowledgeDelivery(token) }
        }

        @JavascriptInterface
        fun showRewarded() {
            runOnUiThread { this@MainActivity.showRewarded() }
        }

        @JavascriptInterface
        fun showInterstitial() {
            runOnUiThread { this@MainActivity.showInterstitial() }
        }
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        pageReady = false
        interstitialAd?.setAdEventListener(null)
        rewardedAd?.setAdEventListener(null)
        interstitialLoader = null
        rewardedLoader = null
        interstitialAd = null
        rewardedAd = null
        billing?.dispose()
        billing = null
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("MyketBridge")
            webView.removeJavascriptInterface("Android")
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        super.onDestroy()
    }
}

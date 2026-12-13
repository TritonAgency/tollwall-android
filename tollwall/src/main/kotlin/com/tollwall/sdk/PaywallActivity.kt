package com.tollwall.sdk

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.tollwall.sdk.internal.BridgeMessage
import com.tollwall.sdk.internal.CssColor
import com.tollwall.sdk.internal.JsonUtil
import com.tollwall.sdk.internal.PaywallSession
import com.tollwall.sdk.internal.PaywallUrls
import com.tollwall.sdk.internal.PurchaseState
import com.tollwall.sdk.internal.SessionError
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The paywall screen: a hardened WebView on the hosted paywall page, with a native loading state,
 * a native error state and the native test purchase sheet. All state lives in the
 * [PaywallSession]; this activity only renders it, so it can be recreated at any time.
 */
internal class PaywallActivity : Activity() {

    private var session: PaywallSession? = null
    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var loadingView: View
    private lateinit var errorView: View
    private var webView: WebView? = null
    private var testSheet: View? = null
    private var barInsets = Insets.NONE
    private var pageHandlesInsets = true
    private var paywallHost = "pay.tollwall.com"
    private var pageShown = false
    private var pageFailed = false
    private var pausedForBrowser = false
    private val loadTimeout = Runnable { if (!pageShown) showError() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val current = Tollwall.session(intent.getStringExtra(EXTRA_SESSION))
        if (current == null || current.finished) {
            // The process was restarted, or the paywall already ended: nothing to show.
            finish()
            return
        }
        session = current
        paywallHost = Tollwall.options()?.paywallHost ?: paywallHost
        pausedForBrowser = savedInstanceState?.getBoolean(STATE_PAUSED_FOR_BROWSER) ?: false
        current.attach()
        buildUi()
        scope.launch { current.state.collect { render(it) } }
        loadPage()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PAUSED_FOR_BROWSER, pausedForBrowser)
    }

    override fun onPause() {
        val state = session?.state?.value
        if (state is PurchaseState.AwaitingBrowser && state.opened) pausedForBrowser = true
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (pausedForBrowser) {
            // Back from the checkout tab (with or without a return link): look for the purchase.
            pausedForBrowser = false
            session?.browserReturned(null)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (testSheet != null) cancelTestSheet() else closeByUser()
    }

    override fun onDestroy() {
        handler.removeCallbacks(loadTimeout)
        scope.cancel()
        hideTestSheet()
        webView?.let {
            root.removeView(it)
            it.removeJavascriptInterface(BRIDGE_NAME)
            it.webViewClient = WebViewClient()
            it.destroy()
        }
        webView = null
        if (isFinishing) session?.screenGone()
        super.onDestroy()
    }

    private fun closeByUser() {
        session?.dismiss()
        finish()
    }

    // ---------------------------------------------------------------- layout

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(color(R.color.tollwall_bg))

        loadingView = ProgressBar(this).apply {
            isIndeterminate = true
            contentDescription = getString(R.string.tollwall_loading)
        }
        root.addView(loadingView, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))

        errorView = buildErrorView()
        errorView.visibility = View.GONE
        root.addView(errorView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))

        setContentView(root)

        // Edge to edge: the page background runs under the system bars, the content is inset.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setBarIcons(resources.getBoolean(R.bool.tollwall_light_bars))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            barInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            applyInsets()
            WindowInsetsCompat.CONSUMED
        }
    }

    /**
     * Keeps content clear of the system bars. The page draws under the bars (its background and
     * grid run edge to edge) and gets the insets as padding of its own shell; when the page cannot
     * take them, the WebView is inset instead. Native views are always inset.
     */
    private fun applyInsets() {
        val bars = barInsets
        errorView.setPadding(dp(32) + bars.left, dp(32) + bars.top, dp(32) + bars.right, dp(32) + bars.bottom)
        testSheet?.let { overlay ->
            (overlay as? FrameLayout)?.getChildAt(0)?.setPadding(dp(24) + bars.left, dp(20), dp(24) + bars.right, dp(24) + bars.bottom)
        }
        val view = webView ?: return
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        val top = if (pageHandlesInsets) 0 else bars.top
        val bottom = if (pageHandlesInsets) 0 else bars.bottom
        if (params.leftMargin != bars.left || params.topMargin != top || params.rightMargin != bars.right || params.bottomMargin != bottom) {
            params.setMargins(bars.left, top, bars.right, bottom)
            view.layoutParams = params
        }
        if (pageShown) pushInsetsToPage()
    }

    /** Hands the vertical insets to the page (CSS pixels) as padding of its shell element. */
    private fun pushInsetsToPage(then: (() -> Unit)? = null) {
        val density = resources.displayMetrics.density
        val top = Math.round(barInsets.top / density)
        val bottom = Math.round(barInsets.bottom / density)
        val script = "(function(t,b){try{var s=document.querySelector('.tw-shell');if(!s)return false;" +
            "s.style.paddingTop='calc(12px + '+t+'px)';s.style.paddingBottom='calc(12px + '+b+'px)';return true}" +
            "catch(e){return false}})($top,$bottom)"
        webView?.evaluateJavascript(script) { result ->
            if (isFinishing || isDestroyed) return@evaluateJavascript
            val handled = result == "true"
            if (handled != pageHandlesInsets) {
                pageHandlesInsets = handled
                applyInsets()
            }
            then?.invoke()
        }
    }

    private fun setBarIcons(darkIcons: Boolean) {
        val controller = WindowCompat.getInsetsController(window, root)
        controller.isAppearanceLightStatusBars = darkIcons
        controller.isAppearanceLightNavigationBars = darkIcons
    }

    private fun buildErrorView(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        column.addView(label(R.string.tollwall_error_title, 20f, R.color.tollwall_fg, bold = true).apply { gravity = Gravity.CENTER })
        column.addView(
            label(R.string.tollwall_error_message, 15f, R.color.tollwall_muted).apply { gravity = Gravity.CENTER },
            spaced(top = 8),
        )
        column.addView(filledButton(R.string.tollwall_try_again) { loadPage() }, spaced(top = 28))
        column.addView(plainButton(R.string.tollwall_not_now) { closeByUser() }, spaced(top = 8))
        return column
    }

    private fun label(resource: Int, sizeSp: Float, colorResource: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            setText(resource)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color(colorResource))
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun filledButton(resource: Int, onClick: () -> Unit): Button = Button(this).apply {
        setText(resource)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(R.color.tollwall_on_accent))
        background = GradientDrawable().apply {
            setColor(color(R.color.tollwall_accent))
            cornerRadius = dp(12).toFloat()
        }
        stateListAnimator = null
        minHeight = dp(52)
        setOnClickListener { onClick() }
    }

    private fun plainButton(resource: Int, onClick: () -> Unit): Button = Button(this).apply {
        setText(resource)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(color(R.color.tollwall_fg))
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(12).toFloat()
        }
        stateListAnimator = null
        minHeight = dp(52)
        setOnClickListener { onClick() }
    }

    private fun spaced(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun color(resource: Int): Int = ContextCompat.getColor(this, resource)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    // ---------------------------------------------------------------- page

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView? = try {
        WebView(this).apply {
            setBackgroundColor(color(R.color.tollwall_bg))
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true // the page is one inline script; it talks through the bridge
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                domStorageEnabled = false
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = true
                setSupportMultipleWindows(false)
                setGeolocationEnabled(false)
                setSupportZoom(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true
            }
            addJavascriptInterface(Bridge(), BRIDGE_NAME)
            webViewClient = Client()
        }
    } catch (e: Throwable) {
        null // no WebView on this device right now (missing, or being updated)
    }

    private fun loadPage() {
        val current = session ?: return
        pageShown = false
        pageFailed = false
        pageHandlesInsets = true
        errorView.visibility = View.GONE
        loadingView.visibility = View.VISIBLE
        var view = webView
        if (view == null) {
            view = createWebView()
            if (view != null) {
                webView = view
                root.addView(view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        }
        applyInsets()
        if (view == null || !PaywallUrls.isOnHost(current.url, paywallHost)) {
            showError()
            return
        }
        view.visibility = View.INVISIBLE
        view.loadUrl(current.url)
        handler.removeCallbacks(loadTimeout)
        handler.postDelayed(loadTimeout, LOAD_TIMEOUT_MILLIS)
    }

    /** The page reported `ready`: reveal it. */
    private fun showPage() {
        if (pageShown || pageFailed) return
        pageShown = true
        handler.removeCallbacks(loadTimeout)
        // Reveal the page only once it has its insets, so it never flashes under the status bar.
        pushInsetsToPage {
            if (pageShown && !pageFailed) {
                loadingView.visibility = View.GONE
                errorView.visibility = View.GONE
                webView?.visibility = View.VISIBLE
            }
        }
        val current = session ?: return
        current.onPresented()
        render(current.state.value)
        matchPageBackground()
    }

    /** Native error state. A paywall that did not load never grants the feature by itself. */
    private fun showError() {
        pageFailed = true
        pageShown = false
        handler.removeCallbacks(loadTimeout)
        webView?.let {
            it.stopLoading()
            it.visibility = View.INVISIBLE
        }
        loadingView.visibility = View.GONE
        errorView.visibility = View.VISIBLE
    }

    /** Paints the area behind the system bars in the page's own background color. */
    private fun matchPageBackground() {
        val script = "(function(){try{var b=getComputedStyle(document.body).backgroundColor;" +
            "if(!b||b==='transparent'||/,\\s*0\\)$/.test(b))b=getComputedStyle(document.documentElement).backgroundColor;" +
            "return b}catch(e){return ''}})()"
        webView?.evaluateJavascript(script) { value ->
            val argb = CssColor.parse(value) ?: return@evaluateJavascript
            if (isFinishing || isDestroyed) return@evaluateJavascript
            root.setBackgroundColor(argb)
            setBarIcons(CssColor.isLight(argb))
        }
    }

    private fun pushState(purchasing: Boolean, error: String?) {
        if (!pageShown) return
        val message = JsonUtil.stringify(mapOf("type" to "state", "purchasing" to purchasing, "error" to error))
        webView?.evaluateJavascript("window.tollwall&&window.tollwall.receive(" + JsonUtil.quote(message) + ");", null)
    }

    /** Opens an https URL outside the paywall (Custom Tab, or any browser). */
    private fun openExternal(url: String?): Boolean {
        if (!PaywallUrls.isHttps(url)) return false
        return try {
            CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, Uri.parse(url))
            true
        } catch (e: Exception) {
            false
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url?.toString()
            // Navigation is locked to the paywall host; everything else leaves the WebView.
            if (PaywallUrls.isOnHost(url, paywallHost)) return false
            if (request?.isForMainFrame == true) openExternal(url)
            return true
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) showError()
        }

        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
            if (request?.isForMainFrame == true) showError()
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            handler?.cancel()
            showError()
        }

        @RequiresApi(Build.VERSION_CODES.O)
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            webView?.let {
                root.removeView(it)
                it.destroy()
            }
            webView = null
            showError()
            return true
        }
    }

    /** `window.TollwallAndroid.postMessage(json)`: the page-to-host half of the bridge. */
    private inner class Bridge {
        @JavascriptInterface
        fun postMessage(json: String?) {
            val message = BridgeMessage.parse(json) ?: return
            runOnUiThread { onBridgeMessage(message) }
        }
    }

    private fun onBridgeMessage(message: BridgeMessage) {
        if (isFinishing || isDestroyed) return
        // Only the paywall page itself may drive the host.
        if (!PaywallUrls.isOnHost(webView?.url, paywallHost)) return
        val current = session ?: return
        when (message.type) {
            "ready" -> showPage()
            "purchase" -> current.purchase(message.productIdentifier)
            "restore" -> current.restore()
            "close" -> closeByUser()
            "open_url" -> openExternal(message.url)
        }
    }

    // ---------------------------------------------------------------- checkout state

    private fun render(state: PurchaseState) {
        when (state) {
            is PurchaseState.Idle -> {
                hideTestSheet()
                pushState(false, state.error?.let { errorText(it) })
            }
            is PurchaseState.AwaitingTestConfirmation -> {
                pushState(true, null)
                showTestSheet(state)
            }
            is PurchaseState.AwaitingBrowser -> {
                hideTestSheet()
                pushState(true, null)
                if (!state.opened) openCheckout(state.url)
            }
            is PurchaseState.Completed -> {
                hideTestSheet()
                finish()
            }
            else -> {
                hideTestSheet()
                pushState(true, null)
            }
        }
    }

    private fun errorText(error: SessionError): String = getString(
        when (error) {
            SessionError.PURCHASE_FAILED -> R.string.tollwall_purchase_error
            SessionError.PURCHASE_PENDING -> R.string.tollwall_purchase_pending
            SessionError.RESTORE_NONE -> R.string.tollwall_restore_none
        },
    )

    private fun openCheckout(url: String) {
        val current = session ?: return
        current.browserOpened()
        if (!openExternal(url)) current.browserFailed()
    }

    // ---------------------------------------------------------------- test purchase sheet

    /**
     * The native "Test purchase" bottom sheet: a scrim over the paywall with the sheet at the
     * bottom edge, running under the navigation bar and padded by its inset.
     */
    private fun showTestSheet(state: PurchaseState.AwaitingTestConfirmation) {
        if (testSheet != null || isFinishing || isDestroyed) return

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the sheet itself do not reach the scrim
            val radius = dp(20).toFloat()
            background = GradientDrawable().apply {
                setColor(color(R.color.tollwall_sheet))
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            label(R.string.tollwall_test_badge, 12f, R.color.tollwall_on_badge, bold = true).apply {
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply {
                    setColor(color(R.color.tollwall_badge))
                    cornerRadius = dp(999).toFloat()
                }
            },
        )
        header.addView(
            label(R.string.tollwall_test_title, 20f, R.color.tollwall_fg, bold = true),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(10) },
        )
        sheet.addView(header)
        sheet.addView(
            TextView(this).apply {
                text = state.product.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(color(R.color.tollwall_fg))
                setTypeface(typeface, Typeface.BOLD)
            },
            spaced(top = 20),
        )
        val price = state.product.formattedPeriod ?: state.product.formattedPrice
        if (price != null) {
            sheet.addView(
                TextView(this).apply {
                    text = price
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(color(R.color.tollwall_fg))
                },
                spaced(top = 2),
            )
        }
        sheet.addView(label(R.string.tollwall_test_notice, 14f, R.color.tollwall_muted), spaced(top = 12))
        sheet.addView(
            filledButton(R.string.tollwall_test_simulate) { session?.confirmTestPurchase(simulate = true) },
            spaced(top = 24),
        )
        sheet.addView(plainButton(R.string.tollwall_test_cancel) { cancelTestSheet() }, spaced(top = 8))

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(SCRIM_COLOR)
            isClickable = true
            setOnClickListener { cancelTestSheet() } // a tap outside the sheet cancels
        }
        overlay.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        testSheet = overlay
        applyInsets()
    }

    private fun cancelTestSheet() {
        session?.confirmTestPurchase(simulate = false)
    }

    private fun hideTestSheet() {
        testSheet?.let { root.removeView(it) }
        testSheet = null
    }

    internal companion object {
        private const val EXTRA_SESSION = "com.tollwall.sdk.SESSION"
        private const val STATE_PAUSED_FOR_BROWSER = "tollwall_paused_for_browser"
        private const val BRIDGE_NAME = "TollwallAndroid"
        private const val LOAD_TIMEOUT_MILLIS = 20_000L
        private const val SCRIM_COLOR = 0x99000000.toInt()

        fun intent(context: Context, sessionId: String): Intent =
            Intent(context, PaywallActivity::class.java).putExtra(EXTRA_SESSION, sessionId)
    }
}

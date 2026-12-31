package com.neboer.ecode

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.math.BigDecimal

/**
 * 校园卡充值页面:
 * - 首选官方 H5 通道(`POST /h5onlinepay`),拦截 `alipays://` / `weixin://` / `intent://`
 *   直接唤起支付宝 / 微信 App 支付;
 * - 若 H5 通道不可用或用户主动选择扫码,回退到 PC 扫码通道(`POST /onlinepay`)。
 * 支付完成后置位 [pendingBalanceRefresh] 并返回 `RESULT_OK`,由主界面在 `onResume` 自动刷新余额。
 */
class RechargeActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "RechargeActivity"
        private const val POLL_INTERVAL_MS = 3_000L
        private const val PAY_QR_PX = 560
        private val AMOUNT_REGEX = Regex("""^(0|[1-9]\d{0,3})(\.\d{1,2})?$""")
        private val AMOUNT_MIN = BigDecimal("0.01")
        private val AMOUNT_MAX = BigDecimal("1000")

        @Volatile
        private var pendingBalanceRefresh = false

        /** 主界面 onResume 消费:只要本次会话内充值成功过,就强制刷新一次余额 */
        fun consumePendingBalanceRefresh(): Boolean {
            if (!pendingBalanceRefresh) return false
            pendingBalanceRefresh = false
            return true
        }
    }

    private lateinit var payClient: PayClient
    private lateinit var credentialStore: CredentialStore
    private lateinit var toolbar: MaterialToolbar
    private lateinit var progress: LinearProgressIndicator
    private lateinit var panelInput: View
    private lateinit var panelWaiting: View
    private lateinit var panelQr: View
    private lateinit var webPay: WebView

    private lateinit var tilAmount: TextInputLayout
    private lateinit var etAmount: TextInputEditText
    private lateinit var presetButtons: List<Pair<MaterialButton, BigDecimal>>
    private lateinit var cardMethodAlipay: MaterialCardView
    private lateinit var cardMethodWechat: MaterialCardView
    private lateinit var ivRadioAlipay: ImageView
    private lateinit var ivRadioWechat: ImageView
    private lateinit var tvMethodAlipay: TextView
    private lateinit var tvMethodWechat: TextView
    private lateinit var btnPayNow: MaterialButton
    private lateinit var btnPayByQr: MaterialButton

    private lateinit var tvWaitingTitle: TextView
    private lateinit var tvWaitingAmount: TextView
    private lateinit var tvWaitingOrder: TextView
    private lateinit var btnCheckPaid: MaterialButton
    private lateinit var btnFallbackQr: MaterialButton

    private lateinit var tvQrOrder: TextView
    private lateinit var ivPayQr: ImageView
    private lateinit var btnSaveQr: MaterialButton
    private lateinit var btnCheckPaidQr: MaterialButton

    private var busy = false
    private var selectedMethod: PayMethod = PayMethod.ALIPAY
    private var currentOrder: RechargeOrder? = null
    private var currentMethod: PayMethod = PayMethod.ALIPAY
    private var qrBitmap: Bitmap? = null
    private var requestJob: Job? = null
    private var pollJob: Job? = null
    private var saveJob: Job? = null
    private var paymentLaunched = false
    private var paidReported = false

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            performSaveQrToGallery()
        } else {
            Toast.makeText(this, R.string.recharge_save_qr_permission_denied, Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recharge)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootRechargeLayout)) { view, insets ->
            val statusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBarInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            findViewById<View>(R.id.toolbarRecharge).updatePadding(top = statusBarInsets.top)
            view.updatePadding(bottom = navBarInsets.bottom)
            insets
        }

        payClient = PayClient(AppHttp.client)
        credentialStore = CredentialStore(this)

        toolbar = findViewById(R.id.toolbarRecharge)
        progress = findViewById(R.id.progressRecharge)
        panelInput = findViewById(R.id.panelInput)
        panelWaiting = findViewById(R.id.panelWaiting)
        panelQr = findViewById(R.id.panelQr)
        webPay = findViewById(R.id.webPay)

        tilAmount = findViewById(R.id.tilAmount)
        etAmount = findViewById(R.id.etAmount)
        cardMethodAlipay = findViewById(R.id.cardMethodAlipay)
        cardMethodWechat = findViewById(R.id.cardMethodWechat)
        ivRadioAlipay = findViewById(R.id.ivRadioAlipay)
        ivRadioWechat = findViewById(R.id.ivRadioWechat)
        tvMethodAlipay = findViewById(R.id.tvMethodAlipay)
        tvMethodWechat = findViewById(R.id.tvMethodWechat)
        btnPayNow = findViewById(R.id.btnPayNow)
        btnPayByQr = findViewById(R.id.btnPayByQr)

        tvWaitingTitle = findViewById(R.id.tvWaitingTitle)
        tvWaitingAmount = findViewById(R.id.tvWaitingAmount)
        tvWaitingOrder = findViewById(R.id.tvWaitingOrder)
        btnCheckPaid = findViewById(R.id.btnCheckPaid)
        btnFallbackQr = findViewById(R.id.btnFallbackQr)

        tvQrOrder = findViewById(R.id.tvQrOrder)
        ivPayQr = findViewById(R.id.ivPayQr)
        btnSaveQr = findViewById(R.id.btnSaveQr)
        btnCheckPaidQr = findViewById(R.id.btnCheckPaidQr)

        toolbar.setNavigationOnClickListener { handleBackNavigation() }
        onBackPressedDispatcher.addCallback(this) { handleBackNavigation() }

        val btnPreset20: MaterialButton = findViewById(R.id.btnPreset20)
        val btnPreset50: MaterialButton = findViewById(R.id.btnPreset50)
        val btnPreset100: MaterialButton = findViewById(R.id.btnPreset100)
        val btnPreset200: MaterialButton = findViewById(R.id.btnPreset200)
        presetButtons = listOf(
            btnPreset20 to BigDecimal("20"),
            btnPreset50 to BigDecimal("50"),
            btnPreset100 to BigDecimal("100"),
            btnPreset200 to BigDecimal("200"),
        )
        btnPreset20.setOnClickListener { selectPresetAmount(getString(R.string.recharge_preset_20_value)) }
        btnPreset50.setOnClickListener { selectPresetAmount(getString(R.string.recharge_preset_50_value)) }
        btnPreset100.setOnClickListener { selectPresetAmount(getString(R.string.recharge_preset_100_value)) }
        btnPreset200.setOnClickListener { selectPresetAmount(getString(R.string.recharge_preset_200_value)) }

        etAmount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                tilAmount.error = null
                updatePresetSelection(s?.toString()?.trim().orEmpty())
            }
        })
        updatePresetSelection("")

        cardMethodAlipay.setOnClickListener { selectPayMethod(PayMethod.ALIPAY) }
        cardMethodWechat.setOnClickListener { selectPayMethod(PayMethod.WECHAT) }
        selectPayMethod(PayMethod.ALIPAY)

        btnPayNow.setOnClickListener { startRecharge(preferQr = false) }
        btnPayByQr.setOnClickListener { startRecharge(preferQr = true) }

        btnCheckPaid.setOnClickListener { checkOrderNow(showUnpaidToast = true) }
        btnCheckPaidQr.setOnClickListener { checkOrderNow(showUnpaidToast = true) }
        btnSaveQr.setOnClickListener { saveQrToGallery() }

        btnFallbackQr.setOnClickListener {
            if (busy) return@setOnClickListener
            val order = currentOrder ?: return@setOnClickListener
            launchQrPayment(order, currentMethod, allowRelogin = true)
        }
        findViewById<MaterialButton>(R.id.btnBackToInputFromWait).setOnClickListener { resetToInput() }
        findViewById<MaterialButton>(R.id.btnBackToInputFromQr).setOnClickListener { resetToInput() }

        setupWebView()
        showOnly(panelInput)
    }

    private fun selectPresetAmount(value: String) {
        etAmount.setText(value)
        etAmount.setSelection(value.length)
    }

    private fun updatePresetSelection(raw: String) {
        val current = raw.toBigDecimalOrNull()
        val selectedBg = ColorStateList.valueOf(getColor(R.color.md_theme_primary_container))
        val selectedFg = getColor(R.color.md_theme_on_primary_container)
        val idleBg = ColorStateList.valueOf(getColor(R.color.quiet_well))
        val idleFg = getColor(R.color.md_theme_on_surface_variant)

        presetButtons.forEach { (button, amount) ->
            val matched = current != null && current.compareTo(amount) == 0
            button.backgroundTintList = if (matched) selectedBg else idleBg
            button.setTextColor(if (matched) selectedFg else idleFg)
            button.setTypeface(null, if (matched) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun selectPayMethod(method: PayMethod) {
        selectedMethod = method
        val isAlipay = method == PayMethod.ALIPAY

        cardMethodAlipay.setCardBackgroundColor(
            getColor(if (isAlipay) R.color.quiet_row_selected else R.color.md_theme_surface_container)
        )
        ivRadioAlipay.setImageResource(
            if (isAlipay) R.drawable.ic_radio_checked else R.drawable.ic_radio_unchecked
        )
        tvMethodAlipay.setTypeface(null, if (isAlipay) Typeface.BOLD else Typeface.NORMAL)

        cardMethodWechat.setCardBackgroundColor(
            getColor(if (!isAlipay) R.color.quiet_row_selected else R.color.md_theme_surface_container)
        )
        ivRadioWechat.setImageResource(
            if (!isAlipay) R.drawable.ic_radio_checked else R.drawable.ic_radio_unchecked
        )
        tvMethodWechat.setTypeface(null, if (!isAlipay) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun handleBackNavigation() {
        if (webPay.visibility == View.VISIBLE) {
            if (webPay.canGoBack()) {
                webPay.goBack()
            } else {
                webPay.stopLoading()
                webPay.loadUrl("about:blank")
                val order = currentOrder
                if (order != null) {
                    showWaitingPanel(order, currentMethod)
                } else {
                    resetToInput()
                }
            }
            return
        }
        finish()
    }

    override fun onResume() {
        super.onResume()
        val order = currentOrder
        if (paymentLaunched && order != null && !paidReported) {
            checkOrderNow(showUnpaidToast = false)
            startPolling(order.orderNo)
        }
    }

    override fun onPause() {
        pollJob?.cancel()
        pollJob = null
        super.onPause()
    }

    override fun onDestroy() {
        pollJob?.cancel()
        requestJob?.cancel()
        saveJob?.cancel()
        qrBitmap = null
        (webPay.parent as? ViewGroup)?.removeView(webPay)
        webPay.stopLoading()
        webPay.destroy()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webPay.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = UserAgent.current
        }
        webPay.webChromeClient = WebChromeClient()
        webPay.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                return handlePaymentUri(uri)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url.isNullOrBlank()) return false
                return handlePaymentUri(Uri.parse(url))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!url.isNullOrBlank() && isPayFinishUrl(Uri.parse(url))) {
                    checkOrderNow(showUnpaidToast = false)
                }
            }
        }
    }

    /**
     * 严格校验主机名与路径前缀,绝不用整串 contains:
     * 第三方收银台跳转 URL 的 query 参数(如 return_url=...)里常携带 payFinish,
     * 子串匹配会提前拦掉正常支付跳转。
     */
    private fun isPayFinishUrl(uri: Uri): Boolean =
        uri.host == PayClient.PAY_HOST && uri.path?.startsWith("/payFinish") == true

    private fun handlePaymentUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        val url = uri.toString()

        if (isPayFinishUrl(uri)) {
            checkOrderNow(showUnpaidToast = false)
            return true
        }

        // 支付宝 / 微信 / intent 深链 → 直接拉起外部 App
        if (scheme == "alipays" || scheme == "alipay" || scheme == "weixin" || scheme == "wechat" || scheme == "intent") {
            var fallbackUrl: String? = null
            return try {
                val intent = if (scheme == "intent") {
                    Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                        // 防止恶意/被劫持的 intent:// 指定本应用非导出组件或任意选择器
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        component = null
                        selector = null
                        fallbackUrl = getStringExtra("browser_fallback_url")
                    }
                } else {
                    Intent(Intent.ACTION_VIEW, uri)
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                paymentLaunched = true
                currentOrder?.let { showWaitingPanel(it, currentMethod) }
                true
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "未安装对应支付应用: $scheme")
                val safeFallback = fallbackUrl?.takeIf {
                    val fbScheme = Uri.parse(it).scheme?.lowercase()
                    fbScheme == "http" || fbScheme == "https"
                }
                if (safeFallback != null) {
                    showOnly(webPay)
                    paymentLaunched = true
                    webPay.loadUrl(safeFallback)
                    currentOrder?.let { startPolling(it.orderNo) }
                    return true
                }
                val tipRes = if (scheme.startsWith("ali")) {
                    R.string.recharge_alipay_not_installed
                } else {
                    R.string.recharge_wechat_not_installed
                }
                Toast.makeText(this, tipRes, Toast.LENGTH_LONG).show()
                currentOrder?.let { showWaitingPanel(it, currentMethod) }
                true
            } catch (e: Exception) {
                Log.w(TAG, "拉起支付应用失败: $scheme", e)
                Toast.makeText(this, R.string.recharge_launch_app_failed, Toast.LENGTH_LONG).show()
                currentOrder?.let { showWaitingPanel(it, currentMethod) }
                true
            }
        }
        return false
    }

    private fun startRecharge(preferQr: Boolean, allowRelogin: Boolean = true) {
        if (busy) return
        val amountText = etAmount.text?.toString()?.trim().orEmpty()
        val validated = validateAmount(amountText)
        if (validated == null) {
            tilAmount.error = getString(R.string.recharge_error_amount)
            return
        }
        tilAmount.error = null
        val method = selectedMethod
        currentMethod = method
        paidReported = false

        setBusy(true)
        requestJob?.cancel()
        requestJob = lifecycleScope.launch {
            val createResult = withContext(Dispatchers.IO) {
                payClient.createRechargeOrder(validated)
            }
            when (createResult) {
                CreateOrderResult.NeedLogin -> {
                    when (if (allowRelogin) trySilentRelogin() else ReloginAction.FALLBACK_LOGIN) {
                        ReloginAction.RETRY -> {
                            setBusy(false)
                            startRecharge(preferQr = preferQr, allowRelogin = false)
                        }
                        ReloginAction.HANDLED -> setBusy(false)
                        ReloginAction.FALLBACK_LOGIN -> {
                            setBusy(false)
                            redirectToLogin()
                        }
                    }
                }
                is CreateOrderResult.Failed -> {
                    setBusy(false)
                    Toast.makeText(this@RechargeActivity, createResult.message, Toast.LENGTH_LONG).show()
                }
                is CreateOrderResult.Success -> {
                    currentOrder = createResult.order
                    if (preferQr) {
                        launchQrPayment(createResult.order, method, allowRelogin = allowRelogin)
                    } else {
                        launchH5Payment(createResult.order, method, allowRelogin = allowRelogin)
                    }
                }
            }
        }
    }

    private fun launchH5Payment(order: RechargeOrder, method: PayMethod, allowRelogin: Boolean) {
        setBusy(true)
        requestJob?.cancel()
        requestJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                payClient.submitH5Pay(order, method)
            }
            when (result) {
                H5PayResult.NeedLogin -> {
                    when (if (allowRelogin) trySilentRelogin() else ReloginAction.FALLBACK_LOGIN) {
                        ReloginAction.RETRY -> launchH5Payment(order, method, allowRelogin = false)
                        ReloginAction.HANDLED -> setBusy(false)
                        ReloginAction.FALLBACK_LOGIN -> {
                            setBusy(false)
                            redirectToLogin()
                        }
                    }
                }
                is H5PayResult.Redirect -> {
                    setBusy(false)
                    val uri = Uri.parse(result.url)
                    if (!handlePaymentUri(uri)) {
                        showOnly(webPay)
                        paymentLaunched = true
                        val headers = mapOf("Referer" to "${PayClient.PAY_ORIGIN}/")
                        webPay.loadUrl(result.url, headers)
                        startPolling(order.orderNo)
                    }
                }
                is H5PayResult.Html -> {
                    setBusy(false)
                    showOnly(webPay)
                    paymentLaunched = true
                    webPay.loadDataWithBaseURL(result.baseUrl, result.html, "text/html", "UTF-8", null)
                    startPolling(order.orderNo)
                }
                is H5PayResult.Failed -> {
                    setBusy(false)
                    Log.w(TAG, "H5 通道失败: ${result.message}, 自动提示改用扫码")
                    Toast.makeText(
                        this@RechargeActivity,
                        getString(R.string.recharge_h5_fallback, result.message),
                        Toast.LENGTH_LONG,
                    ).show()
                    showWaitingPanel(order, method)
                }
            }
        }
    }

    private fun launchQrPayment(order: RechargeOrder, method: PayMethod, allowRelogin: Boolean) {
        setBusy(true)
        requestJob?.cancel()
        requestJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                payClient.submitPcQrPay(order, method)
            }
            when (result) {
                PcPayResult.NeedLogin -> {
                    when (if (allowRelogin) trySilentRelogin() else ReloginAction.FALLBACK_LOGIN) {
                        ReloginAction.RETRY -> launchQrPayment(order, method, allowRelogin = false)
                        ReloginAction.HANDLED -> setBusy(false)
                        ReloginAction.FALLBACK_LOGIN -> {
                            setBusy(false)
                            redirectToLogin()
                        }
                    }
                }
                is PcPayResult.WeChatQr -> {
                    val bitmap = withContext(Dispatchers.Default) {
                        runCatching {
                            QrBitmapRenderer.render(result.qrContent, PAY_QR_PX, hdr = false)
                        }.getOrNull()
                    }
                    setBusy(false)
                    if (bitmap == null) {
                        Log.e(TAG, "微信支付二维码生成失败")
                        Toast.makeText(
                            this@RechargeActivity,
                            R.string.recharge_qr_render_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                        return@launch
                    }
                    qrBitmap = bitmap
                    ivPayQr.setImageBitmap(bitmap)
                    tvQrOrder.text = getString(R.string.recharge_qr_order_format, order.amountYuan, order.orderNo)
                    showOnly(panelQr)
                    paymentLaunched = true
                    startPolling(order.orderNo)
                }
                is PcPayResult.Html -> {
                    setBusy(false)
                    showOnly(webPay)
                    paymentLaunched = true
                    webPay.loadDataWithBaseURL(result.baseUrl, result.html, "text/html", "UTF-8", null)
                    startPolling(order.orderNo)
                }
                is PcPayResult.Failed -> {
                    setBusy(false)
                    Toast.makeText(this@RechargeActivity, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private enum class ReloginAction { RETRY, HANDLED, FALLBACK_LOGIN }

    /** CASTGC 过期导致缴费大厅会话失效时,优先走应用已有的静默续期 */
    private suspend fun trySilentRelogin(): ReloginAction {
        val outcome = SilentRelogin.run(this@RechargeActivity, credentialStore)
        Log.i(TAG, "充值触发静默重登结局: ${SilentLogin.nameOf(outcome)}")
        return when (outcome) {
            SilentLoginOutcome.Success -> ReloginAction.RETRY
            is SilentLoginOutcome.NeedSecondFactor -> {
                if (!isFinishing && !isDestroyed) {
                    startActivity(LoginActivity.intentForSecondFactor(this, outcome.form))
                }
                ReloginAction.HANDLED
            }
            SilentLoginOutcome.Rejected -> {
                if (!isFinishing && !isDestroyed) {
                    startActivity(LoginActivity.intentForInvalidPassword(this))
                }
                ReloginAction.HANDLED
            }
            SilentLoginOutcome.Unavailable, is SilentLoginOutcome.Error -> ReloginAction.FALLBACK_LOGIN
        }
    }

    private fun redirectToLogin() {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, R.string.recharge_need_login, Toast.LENGTH_LONG).show()
        startActivity(Intent(this, LoginActivity::class.java))
    }

    private fun showWaitingPanel(order: RechargeOrder, method: PayMethod) {
        val label = if (method == PayMethod.WECHAT) {
            getString(R.string.recharge_method_wechat)
        } else {
            getString(R.string.recharge_method_alipay)
        }
        tvWaitingTitle.text = getString(R.string.recharge_waiting_title_with_method, label)
        tvWaitingAmount.text = getString(R.string.balance_format, order.amountYuan)
        tvWaitingOrder.text = getString(R.string.recharge_order_no_format, order.orderNo)
        showOnly(panelWaiting)
        startPolling(order.orderNo)
    }

    private fun startPolling(orderNo: String) {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive && !paidReported) {
                delay(POLL_INTERVAL_MS)
                val status = withContext(Dispatchers.IO) {
                    payClient.queryOrderPaid(orderNo)
                }
                when (status) {
                    OrderQueryResult.Paid -> {
                        onOrderPaid()
                        break
                    }
                    OrderQueryResult.NeedLogin -> {
                        Log.w(TAG, "查单轮询遇到会话失效,停止自动轮询")
                        break
                    }
                    is OrderQueryResult.Unpaid, is OrderQueryResult.Failed -> Unit
                }
            }
        }
    }

    private fun checkOrderNow(showUnpaidToast: Boolean, allowRelogin: Boolean = true) {
        val order = currentOrder ?: return
        if (paidReported || busy) return
        setBusy(true)
        requestJob?.cancel()
        requestJob = lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                payClient.queryOrderPaid(order.orderNo)
            }
            when (status) {
                OrderQueryResult.Paid -> {
                    setBusy(false)
                    onOrderPaid()
                }
                OrderQueryResult.NeedLogin -> {
                    when (if (allowRelogin) trySilentRelogin() else ReloginAction.FALLBACK_LOGIN) {
                        ReloginAction.RETRY -> {
                            setBusy(false)
                            checkOrderNow(showUnpaidToast = showUnpaidToast, allowRelogin = false)
                        }
                        ReloginAction.HANDLED -> setBusy(false)
                        ReloginAction.FALLBACK_LOGIN -> {
                            setBusy(false)
                            if (showUnpaidToast) redirectToLogin()
                        }
                    }
                }
                is OrderQueryResult.Unpaid -> {
                    setBusy(false)
                    if (showUnpaidToast) {
                        Toast.makeText(this@RechargeActivity, R.string.recharge_not_paid_yet, Toast.LENGTH_SHORT).show()
                    }
                }
                is OrderQueryResult.Failed -> {
                    setBusy(false)
                    if (showUnpaidToast) {
                        Toast.makeText(this@RechargeActivity, status.message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun onOrderPaid() {
        if (paidReported) return
        paidReported = true
        pendingBalanceRefresh = true
        pollJob?.cancel()
        Toast.makeText(this, R.string.recharge_success, Toast.LENGTH_LONG).show()
        setResult(RESULT_OK)
        finish()
    }

    private fun saveQrToGallery() {
        if (qrBitmap == null || saveJob?.isActive == true) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        performSaveQrToGallery()
    }

    private fun performSaveQrToGallery() {
        val bitmap = qrBitmap ?: return
        if (saveJob?.isActive == true) return
        val fileName = "NEU_Pay_${System.currentTimeMillis()}.png"
        btnSaveQr.isEnabled = false
        saveJob = lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveQrViaMediaStore(bitmap, fileName)
                } else {
                    saveQrLegacyPublicDir(bitmap, fileName)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            btnSaveQr.isEnabled = true
            Toast.makeText(
                this@RechargeActivity,
                if (saved) R.string.recharge_save_qr_ok else R.string.recharge_save_qr_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun saveQrViaMediaStore(bitmap: Bitmap, fileName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/NEU-Ecode")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        return try {
            val compressed = contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } == true
            if (!compressed) {
                contentResolver.delete(uri, null, null)
                return false
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            Log.w(TAG, "保存二维码失败(MediaStore)", e)
            runCatching { contentResolver.delete(uri, null, null) }
            false
        }
    }

    private fun saveQrLegacyPublicDir(bitmap: Bitmap, fileName: String): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "NEU-Ecode",
            )
            if (!dir.exists() && !dir.mkdirs()) return false
            val file = File(dir, fileName)
            val ok = FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (!ok) {
                file.delete()
                return false
            }
            MediaScannerConnection.scanFile(
                applicationContext,
                arrayOf(file.absolutePath),
                arrayOf("image/png"),
                null,
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "保存二维码失败(Legacy)", e)
            false
        }
    }

    private fun resetToInput() {
        pollJob?.cancel()
        pollJob = null
        requestJob?.cancel()
        requestJob = null
        setBusy(false)
        paymentLaunched = false
        currentOrder = null
        webPay.stopLoading()
        webPay.loadUrl("about:blank")
        showOnly(panelInput)
    }

    private fun showOnly(target: View) {
        panelInput.visibility = if (target == panelInput) View.VISIBLE else View.GONE
        panelWaiting.visibility = if (target == panelWaiting) View.VISIBLE else View.GONE
        panelQr.visibility = if (target == panelQr) View.VISIBLE else View.GONE
        webPay.visibility = if (target == webPay) View.VISIBLE else View.GONE
    }

    private fun setBusy(value: Boolean) {
        busy = value
        progress.visibility = if (value) View.VISIBLE else View.GONE
        btnPayNow.isEnabled = !value
        btnPayByQr.isEnabled = !value
        btnCheckPaid.isEnabled = !value
        btnCheckPaidQr.isEnabled = !value
        btnFallbackQr.isEnabled = !value
    }

    private fun validateAmount(raw: String): String? {
        if (!AMOUNT_REGEX.matches(raw)) return null
        val decimal = raw.toBigDecimalOrNull() ?: return null
        if (decimal < AMOUNT_MIN || decimal > AMOUNT_MAX) return null
        return decimal.stripTrailingZeros().toPlainString()
    }
}

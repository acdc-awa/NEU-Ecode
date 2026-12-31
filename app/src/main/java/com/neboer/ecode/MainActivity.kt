package com.neboer.ecode

import android.animation.ObjectAnimator
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"

        /** qrInvalidTime 到期后延迟该毫秒数再拉新码 */
        private const val QR_EXPIRE_BUFFER_MS = 500L

        /** 服务端未给 qrInvalidTime 时的兜底轮询间隔 */
        private const val QR_FALLBACK_INTERVAL_MS = 10_000L

        /** 网络异常重试:首次 5s,翻倍,上限 30s */
        private const val NET_RETRY_BASE_MS = 5_000L
        private const val NET_RETRY_MAX_MS = 30_000L

        /**
         * 门户会话保活间隔。CASTGC 只有 2 小时且无法续期,门户余额靠的 CK_LC/CK_VL 只能
         * 由"兑一次票"重新签发,所以前台定期打一发:凭据还活着就把 SESS_ID 窗口往后推,
         * 已经死了就在 CASTGC 还在的 2 小时窗口内静默重建。
         */
        private const val PORTAL_KEEPALIVE_INTERVAL_MS = 30 * 60 * 1000L

        /** 另有一发静默重登在跑时,等它收场再重试拉码的间隔(见 AuthExpired 分支) */
        private const val SILENT_RELOGIN_WAIT_MS = 3_000L

        /** 二维码位图边长(px) */
        private const val QR_BITMAP_PX = 560
    }

    private enum class BalanceVisualState {
        NORMAL, LOADING, UNKNOWN, ERROR,
    }

    private lateinit var apiClient: EcodeApiClient
    private lateinit var portalClient: PortalClient
    private lateinit var settings: AppSettings

    private lateinit var tvUsername: TextView
    private lateinit var cardStatusPill: MaterialCardView
    private lateinit var tvStatus: TextView
    private lateinit var cardBalance: MaterialCardView
    private lateinit var ivWallet: ImageView
    private lateinit var tvBalanceLabel: TextView
    private lateinit var tvBalance: TextView
    private lateinit var btnRefreshBalance: ImageButton
    private lateinit var ivQRCode: ImageView
    private lateinit var layoutQRPlaceholder: View
    private lateinit var ivPlaceholderIcon: ImageView
    private lateinit var tvPlaceholderText: TextView
    private lateinit var btnLogin: MaterialButton
    private lateinit var cardQRCode: MaterialCardView
    private lateinit var btnHelp: ImageButton
    private lateinit var btnSettings: ImageButton

    private var refreshJob: Job? = null
    private var balanceJob: Job? = null
    private var keepAliveJob: Job? = null
    private var balanceSpin: ObjectAnimator? = null
    private var qrBitmap: Bitmap? = null
    private var currentQrCode: String? = null
    private var lastAppliedHdr: Boolean = false
    private var qrVisible: Boolean = true
    private var originalBrightness: Float = -1f
    private var lastBackPressTime: Long = 0

    /** UI 层登录态:决定主界面显示数据还是空态(会话唯一来源仍是 CookieManager) */
    private var loggedIn: Boolean = false

    /** 本次会话是否已自动拉过一次余额(登录成功回主界面刷一次,之后仅手动) */
    private var balanceAutoLoaded: Boolean = false

    private lateinit var credentialStore: CredentialStore

    /**
     * 上一次静默重登"成功"之后二维码又立刻报会话失效。
     *
     * 它在 AuthExpired 分支里与 `SilentLogin.decide()` **并列**判断,不能只放在 decide() 的
     * 非 ALLOW 分支里:成功后写下的 60s 冷却一过,ALLOW 就会回来,那样这道门等于失效。
     */
    private var silentReloginUnhelpful = false

    /** 正在跑的静默重登。同时只允许一发:两个触发点可能同时判定会话失效 */
    private var silentLoginJob: Job? = null

    /**
     * 静默重登的入口:一个普通协程,不经过任何界面([SilentRelogin] 直接走 CAS 协议)。
     *
     * 返回 true = 这一发归本方法收场;返回 false = 已有一发在跑,本次既没登录也没回调。
     */
    private fun runSilentRelogin(onSuccess: () -> Unit, onFailure: () -> Unit): Boolean {
        if (silentLoginJob?.isActive == true) {
            Log.i(TAG, "已有一发静默重登在跑,本次跳过")
            return false
        }
        silentLoginJob = lifecycleScope.launch {
            val outcome = SilentRelogin.run(this@MainActivity, credentialStore)
            Log.i(TAG, "静默重登结局: ${SilentLogin.nameOf(outcome)}")
            when (outcome) {
                SilentLoginOutcome.Success -> {
                    if (!WebViewCookieJar.hasEcodeSession()) {
                        Log.w(TAG, "静默重登已通过真校验,但本地读不到 SESSION cookie")
                    }
                    loggedIn = true
                    renderSessionState()
                    onSuccess()
                }

                is SilentLoginOutcome.NeedSecondFactor -> {
                    Log.i(TAG, "静默续期需要二次验证,转交登录页继续(复用已通过账密的二验表单)")
                    onFailure()
                    openLoginForSecondFactor(outcome.form)
                }

                SilentLoginOutcome.Rejected -> {
                    Log.w(TAG, "保存的账号密码被拒,转交登录页重新登录")
                    onFailure()
                    openLoginForPasswordInvalid()
                }

                is SilentLoginOutcome.Error -> {
                    Toast.makeText(this@MainActivity, R.string.silent_login_failed, Toast.LENGTH_LONG).show()
                    onFailure()
                }

                SilentLoginOutcome.Unavailable -> {
                    Log.i(
                        TAG,
                        "静默重登未执行(${SilentLogin.describe(this@MainActivity, credentialStore)}),退回空态",
                    )
                    onFailure()
                }
            }
        }
        return true
    }

    /** 打开登录页的二次验证面板,带上刚才那张已被服务端接受的表单 */
    private fun openLoginForSecondFactor(form: CasSecondFactorForm) {
        if (isFinishing || isDestroyed) return
        Log.i(TAG, "转到登录页二次验证面板")
        startActivity(LoginActivity.intentForSecondFactor(this, form))
    }

    /** 打开登录页,提示保存的密码已失效(账号预填、密码清空) */
    private fun openLoginForPasswordInvalid() {
        if (isFinishing || isDestroyed) return
        Log.i(TAG, "转到登录页,保存的密码已失效")
        startActivity(LoginActivity.intentForInvalidPassword(this))
    }

    /**
     * 二维码会话确实死了(CASTGC 失效、静默重登也没救回来):退回空态让用户手动登录。
     * 只清 ecode 域自己的 cookie,保留 CASTGC 与门户凭据(CK_LC/CK_VL)。
     */
    private fun degradeQrSession() {
        Log.w(TAG, "二维码会话已失效,只清 ecode 域 cookie,保留 CASTGC 与门户凭据")
        WebViewCookieJar.clearEcodeSession()
        loggedIn = false
        silentReloginUnhelpful = false
        renderSessionState()
        showStatusPill(getString(R.string.login_expired), isError = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate")
        setContentView(R.layout.activity_main)

        tvUsername = findViewById(R.id.tvUsername)
        cardStatusPill = findViewById(R.id.cardStatusPill)
        tvStatus = findViewById(R.id.tvStatus)
        cardBalance = findViewById(R.id.cardBalance)
        ivWallet = findViewById(R.id.ivWallet)
        tvBalanceLabel = findViewById(R.id.tvBalanceLabel)
        tvBalance = findViewById(R.id.tvBalance)
        btnRefreshBalance = findViewById(R.id.btnRefreshBalance)
        ivQRCode = findViewById(R.id.ivQRCode)
        layoutQRPlaceholder = findViewById(R.id.layoutQRPlaceholder)
        ivPlaceholderIcon = findViewById(R.id.ivPlaceholderIcon)
        tvPlaceholderText = findViewById(R.id.tvPlaceholderText)
        btnLogin = findViewById(R.id.btnLogin)
        cardQRCode = findViewById(R.id.cardQRCode)
        btnHelp = findViewById(R.id.btnHelp)
        btnSettings = findViewById(R.id.btnSettings)

        settings = AppSettings(this)
        credentialStore = CredentialStore(this)
        UserAgent.adoptWebViewUserAgent(this)
        ApkUpdateDownloader.cleanupInstalled(this)

        originalBrightness = readSystemBrightness()

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootLayout)) { view, insets ->
            val statusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBarInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            findViewById<View>(R.id.layoutHeader).updatePadding(top = statusBarInsets.top)
            view.updatePadding(bottom = navBarInsets.bottom)
            insets
        }

        val okHttpClient = AppHttp.client
        apiClient = EcodeApiClient(okHttpClient)
        portalClient = PortalClient(okHttpClient)

        tvUsername.text = getString(R.string.app_name)

        btnRefreshBalance.setOnClickListener { loadBalance() }
        cardBalance.setOnClickListener { loadBalance() }
        cardBalance.setOnLongClickListener {
            if (!loggedIn) return@setOnLongClickListener false
            startActivity(Intent(this, RechargeActivity::class.java))
            true
        }
        btnLogin.setOnClickListener { openLogin() }
        btnHelp.setOnClickListener { showHelpDialog() }
        btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        cardQRCode.setOnClickListener {
            if (!loggedIn) return@setOnClickListener
            qrVisible = !qrVisible
            applyQRVisibility()
            if (qrVisible) startQRRefresh()
        }

        qrVisible = settings.qrShowOnLaunch
        loggedIn = WebViewCookieJar.hasEcodeSession()
        renderSessionState()
    }

    private fun showHelpDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.help_main_title)
            .setMessage(R.string.help_main_message)
            .setPositiveButton(R.string.help_action_got_it, null)
            .show()
    }

    private fun showStatusPill(message: String, isError: Boolean) {
        val bgColor = getColor(if (isError) R.color.error_pill_background else R.color.quiet_well)
        val fgColor = getColor(if (isError) R.color.error_pill_text else R.color.md_theme_on_surface_variant)
        cardStatusPill.setCardBackgroundColor(bgColor)
        tvStatus.setTextColor(fgColor)
        tvStatus.text = message
        cardStatusPill.visibility = View.VISIBLE
    }

    private fun hideStatusPill() {
        cardStatusPill.visibility = View.GONE
    }

    private fun renderBalancePill(text: String, state: BalanceVisualState) {
        tvBalance.text = text
        when (state) {
            BalanceVisualState.NORMAL -> {
                cardBalance.setCardBackgroundColor(getColor(R.color.md_theme_surface_container))
                ivWallet.imageTintList = ColorStateList.valueOf(getColor(R.color.md_theme_primary))
                tvBalanceLabel.setTextColor(getColor(R.color.md_theme_on_surface_variant))
                tvBalance.setTextColor(getColor(R.color.md_theme_primary))
                btnRefreshBalance.imageTintList = ColorStateList.valueOf(getColor(R.color.md_theme_on_surface_variant))
            }
            BalanceVisualState.LOADING, BalanceVisualState.UNKNOWN -> {
                cardBalance.setCardBackgroundColor(getColor(R.color.md_theme_surface_container))
                ivWallet.imageTintList = ColorStateList.valueOf(getColor(R.color.md_theme_on_surface_variant))
                tvBalanceLabel.setTextColor(getColor(R.color.md_theme_on_surface_variant))
                tvBalance.setTextColor(getColor(R.color.md_theme_on_surface_variant))
                btnRefreshBalance.imageTintList = ColorStateList.valueOf(getColor(R.color.md_theme_on_surface_variant))
            }
            BalanceVisualState.ERROR -> {
                cardBalance.setCardBackgroundColor(getColor(R.color.error_pill_background))
                ivWallet.imageTintList = ColorStateList.valueOf(getColor(R.color.error_pill_text))
                tvBalanceLabel.setTextColor(getColor(R.color.error_pill_text))
                tvBalance.setTextColor(getColor(R.color.error_pill_text))
                btnRefreshBalance.imageTintList = ColorStateList.valueOf(getColor(R.color.error_pill_text))
            }
        }
    }

    /** 按登录态渲染整个主界面:已登录 = 二维码/余额数据态;未登录 = 空态 + 去登录按钮 */
    private fun renderSessionState() {
        if (loggedIn) {
            if (qrBitmap == null && qrVisible) {
                showStatusPill(getString(R.string.fetching_qr), isError = false)
            } else {
                hideStatusPill()
            }
            renderBalancePill(getString(R.string.balance_unknown), BalanceVisualState.UNKNOWN)
            btnRefreshBalance.isEnabled = true
            cardBalance.isEnabled = true
            applyQRVisibility()
        } else {
            refreshJob?.cancel()
            refreshJob = null
            balanceJob?.cancel()
            balanceJob = null
            keepAliveJob?.cancel()
            keepAliveJob = null
            balanceAutoLoaded = false
            setBalanceRefreshing(false)
            hideStatusPill()
            renderBalancePill(getString(R.string.balance_unknown), BalanceVisualState.UNKNOWN)
            btnRefreshBalance.isEnabled = false
            cardBalance.isEnabled = false
            qrBitmap = null
            currentQrCode = null
            ivQRCode.setImageBitmap(null)
            ivQRCode.visibility = View.GONE
            layoutQRPlaceholder.visibility = View.VISIBLE
            ivPlaceholderIcon.setImageResource(R.drawable.ic_lock)
            tvPlaceholderText.setText(R.string.not_logged_in_placeholder)
            btnLogin.visibility = View.VISIBLE
            cardQRCode.setCardBackgroundColor(getColor(R.color.md_theme_surface_container))
            applyBrightness(false)
        }
    }

    /** 空态"去登录"按钮:原生登录表单;成功后登录页 CLEAR_TOP 回到这里 */
    private fun openLogin() {
        startActivity(Intent(this, LoginActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        originalBrightness = readSystemBrightness()

        if (silentLoginJob?.isActive != true) {
            val hasSession = WebViewCookieJar.hasEcodeSession()
            if (hasSession != loggedIn) {
                Log.d(TAG, "登录态变化: $loggedIn -> $hasSession")
                if (hasSession) balanceAutoLoaded = false
                loggedIn = hasSession
                renderSessionState()
            }
        }

        val currentHdr = isHdrHighlightActive()
        val savedCode = currentQrCode
        if (loggedIn && qrVisible && savedCode != null && currentHdr != lastAppliedHdr) {
            lastAppliedHdr = currentHdr
            lifecycleScope.launch(Dispatchers.Default) {
                val bitmap = QrBitmapRenderer.render(savedCode, QR_BITMAP_PX, currentHdr)
                withContext(Dispatchers.Main) {
                    if (currentQrCode == savedCode && loggedIn && currentHdr == isHdrHighlightActive()) {
                        qrBitmap = bitmap
                        ivQRCode.setImageBitmap(bitmap)
                    }
                }
            }
        }

        if (loggedIn && qrVisible && refreshJob?.isActive != true) {
            startQRRefresh()
        }
        if (qrVisible) applyBrightness(true)

        val forceRefreshBalance = RechargeActivity.consumePendingBalanceRefresh()
        if (loggedIn && (!balanceAutoLoaded || forceRefreshBalance)) {
            balanceAutoLoaded = true
            loadBalance()
        }

        if (loggedIn && keepAliveJob?.isActive != true) {
            startPortalKeepAlive()
        }
    }

    override fun onPause() {
        super.onPause()
        refreshJob?.cancel()
        refreshJob = null
        keepAliveJob?.cancel()
        keepAliveJob = null
        applyBrightness(false)
    }

    /** 门户会话保活循环:先打一发再等间隔,所以每次回前台都会立即续一次窗口 */
    private fun startPortalKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = lifecycleScope.launch {
            while (isActive) {
                val castgc = WebViewCookieJar.hasCastgc()
                val ok = withContext(Dispatchers.IO) { portalClient.keepSessionAlive() }
                Log.d(TAG, "门户会话保活: ok=$ok, castgc=$castgc")
                delay(PORTAL_KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    /** 前台 + 二维码可见期间的刷新循环 */
    private fun startQRRefresh() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            var netRetryMs = NET_RETRY_BASE_MS
            while (isActive) {
                val result = withContext(Dispatchers.IO) { apiClient.fetchQRCode() }

                when (result) {
                    is QrFetchResult.Success -> {
                        netRetryMs = NET_RETRY_BASE_MS
                        silentReloginUnhelpful = false
                        currentQrCode = result.qrCode
                        val hdr = isHdrHighlightActive()
                        lastAppliedHdr = hdr
                        val bitmap = withContext(Dispatchers.Default) {
                            QrBitmapRenderer.render(result.qrCode, QR_BITMAP_PX, hdr)
                        }
                        qrBitmap = bitmap

                        ivQRCode.alpha = 0.6f
                        ivQRCode.setImageBitmap(bitmap)
                        ivQRCode.animate().alpha(1.0f).setDuration(200L).start()

                        // 正常有效态隐藏状态药丸，保持极简留白
                        hideStatusPill()

                        val nextDelay = result.invalidAtMs
                            ?.let {
                                (it + QR_EXPIRE_BUFFER_MS - System.currentTimeMillis())
                                    .coerceIn(1_000L, 120_000L)
                            }
                            ?: QR_FALLBACK_INTERVAL_MS
                        Log.d(TAG, "二维码已刷新,${nextDelay}ms后拉取下一张")
                        delay(nextDelay)
                    }

                    QrFetchResult.AuthExpired -> {
                        val decision = SilentLogin.decide(this@MainActivity, credentialStore)
                        val started = decision == SilentLogin.Decision.ALLOW &&
                            !silentReloginUnhelpful &&
                            runSilentRelogin(
                                onSuccess = {
                                    silentReloginUnhelpful = true
                                    startQRRefresh()
                                },
                                onFailure = { degradeQrSession() },
                            )
                        if (started) {
                            Log.w(TAG, "ecode 会话已失效,已发起静默重登,本轮循环结束由它收场")
                            showStatusPill(getString(R.string.silent_login_running), isError = false)
                            return@launch
                        }

                        val anotherInFlight = decision == SilentLogin.Decision.IN_FLIGHT ||
                            (decision == SilentLogin.Decision.ALLOW && !silentReloginUnhelpful)
                        if (anotherInFlight) {
                            Log.i(TAG, "已有静默重登在跑,等待其结束后重试拉码")
                            showStatusPill(getString(R.string.silent_login_running), isError = false)
                            delay(SILENT_RELOGIN_WAIT_MS)
                            continue
                        }

                        if (silentReloginUnhelpful) {
                            Log.w(TAG, "上次静默重登自报成功但二维码依旧失效,不再重试,退回空态")
                        } else {
                            Log.i(
                                TAG,
                                "静默重登不可用(${SilentLogin.describe(this@MainActivity, credentialStore)}),直接降级",
                            )
                        }
                        degradeQrSession()
                        return@launch
                    }

                    QrFetchResult.NetworkError -> {
                        showStatusPill(getString(R.string.network_retry), isError = false)
                        delay(netRetryMs)
                        netRetryMs = (netRetryMs * 2).coerceAtMost(NET_RETRY_MAX_MS)
                    }
                }
            }
        }
    }

    /** 启动时和点按钮时拉一次余额(门户个人数据 JSON 接口);进行中重复点击忽略 */
    private fun loadBalance() {
        if (!loggedIn) return
        if (balanceJob?.isActive == true) return
        balanceJob = lifecycleScope.launch {
            setBalanceRefreshing(true)
            renderBalancePill(getString(R.string.balance_loading), BalanceVisualState.LOADING)
            val result = withContext(Dispatchers.IO) {
                portalClient.fetchBalance()
            }
            setBalanceRefreshing(false)
            when (result) {
                is BalanceResult.Success ->
                    renderBalancePill(getString(R.string.balance_format, result.value), BalanceVisualState.NORMAL)

                BalanceResult.NetworkUnreachable -> {
                    Log.w(TAG, "余额网络不可达")
                    Toast.makeText(this@MainActivity, R.string.balance_network_unreachable, Toast.LENGTH_LONG)
                        .show()
                    renderBalancePill(getString(R.string.balance_unknown), BalanceVisualState.UNKNOWN)
                }

                BalanceResult.SessionExpired -> {
                    Log.w(TAG, "余额会话已过期(CASTGC失效),尝试静默重登")
                    renderBalancePill(getString(R.string.balance_loading), BalanceVisualState.LOADING)
                    val started = runSilentRelogin(
                        onSuccess = { loadBalance() },
                        onFailure = {
                            Toast.makeText(this@MainActivity, R.string.balance_session_expired, Toast.LENGTH_LONG)
                                .show()
                            renderBalancePill(getString(R.string.balance_login_required), BalanceVisualState.ERROR)
                        },
                    )
                    if (!started) {
                        Log.i(TAG, "已有静默重登在跑,本次余额不再等待")
                        renderBalancePill(getString(R.string.balance_unknown), BalanceVisualState.UNKNOWN)
                    }
                }

                BalanceResult.Failed -> {
                    Log.w(TAG, "余额获取失败")
                    Toast.makeText(this@MainActivity, R.string.balance_refresh_failed, Toast.LENGTH_SHORT)
                        .show()
                    renderBalancePill(getString(R.string.balance_unknown), BalanceVisualState.UNKNOWN)
                }
            }
        }
    }

    private fun setBalanceRefreshing(refreshing: Boolean) {
        btnRefreshBalance.isEnabled = !refreshing && loggedIn
        cardBalance.isEnabled = !refreshing && loggedIn
        if (refreshing) {
            balanceSpin = ObjectAnimator.ofFloat(btnRefreshBalance, View.ROTATION, 0f, 360f).apply {
                duration = 1_000L
                repeatCount = ObjectAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        } else {
            balanceSpin?.cancel()
            balanceSpin = null
            btnRefreshBalance.rotation = 0f
        }
    }

    private fun isHdrHighlightActive(): Boolean {
        return settings.qrBrightnessMode == QrBrightnessMode.HDR && HdrHelper.isHdrSupported(this)
    }

    /** 已登录时二维码显示/隐藏(隐藏 = 停刷新;显示 = 由调用方重启刷新拉新码) */
    private fun applyQRVisibility() {
        if (qrVisible) {
            ivQRCode.visibility = View.VISIBLE
            layoutQRPlaceholder.visibility = View.GONE
            btnLogin.visibility = View.GONE
            cardQRCode.setCardBackgroundColor(getColor(R.color.qr_canvas_background))
            qrBitmap?.let { ivQRCode.setImageBitmap(it) }
            applyBrightness(true)
        } else {
            ivQRCode.visibility = View.GONE
            layoutQRPlaceholder.visibility = View.VISIBLE
            ivPlaceholderIcon.setImageResource(R.drawable.ic_visibility_off)
            btnLogin.visibility = View.GONE
            cardQRCode.setCardBackgroundColor(getColor(R.color.md_theme_surface_container))
            tvPlaceholderText.setText(R.string.qr_hidden_placeholder)
            hideStatusPill()
            applyBrightness(false)
            refreshJob?.cancel()
            refreshJob = null
        }
    }

    private fun readSystemBrightness(): Float {
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (e: Settings.SettingNotFoundException) {
            0.5f
        }
    }

    private fun applyBrightness(on: Boolean) {
        if (on && qrVisible && loggedIn) {
            val activeHdr = isHdrHighlightActive()
            if (activeHdr) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    window.colorMode = ActivityInfo.COLOR_MODE_HDR
                }
                window.attributes = window.attributes.apply {
                    screenBrightness = originalBrightness
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
                }
                val targetBrightness = if (settings.qrBrightnessMode == QrBrightnessMode.SYSTEM) {
                    originalBrightness
                } else {
                    1.0f
                }
                window.attributes = window.attributes.apply {
                    screenBrightness = targetBrightness
                }
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
            }
            window.attributes = window.attributes.apply {
                screenBrightness = originalBrightness
            }
        }
    }

    @Suppress("MissingSuperCall")
    override fun onBackPressed() {
        when (settings.backPressMode) {
            BackPressMode.SINGLE -> finish()
            BackPressMode.DOUBLE -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressTime < 2000) {
                    finish()
                } else {
                    lastBackPressTime = now
                    Toast.makeText(this, R.string.back_press_again, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        refreshJob?.cancel()
        balanceJob?.cancel()
        keepAliveJob?.cancel()
        balanceSpin?.cancel()
    }
}

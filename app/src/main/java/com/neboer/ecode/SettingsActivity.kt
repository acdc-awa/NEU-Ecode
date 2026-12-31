package com.neboer.ecode

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "SettingsActivity"
    }

    /** 更新页 UI 状态机 */
    private enum class UpdateUiState {
        IDLE, CHECKING, CHECK_FAILED, UP_TO_DATE, AVAILABLE,
        DOWNLOADING, PAUSED, FAILED, DOWNLOADED,
    }

    private data class SheetOption(
        val title: String,
        val subtitle: String,
    )

    private lateinit var settings: AppSettings
    private lateinit var downloader: ApkUpdateDownloader

    private var currentVersion = ""
    private var latestRelease: ReleaseInfo? = null
    private var uiState = UpdateUiState.IDLE
    private var lastMessage = ""
    private var speedEma = 0.0
    private var lastProgressBytes = 0L
    private var lastProgressTime = 0L

    // 视图引用
    private lateinit var btnCheckUpdate: MaterialButton
    private lateinit var tvUpdateStatus: TextView
    private lateinit var tvChangelog: TextView
    private lateinit var progressDownload: LinearProgressIndicator
    private lateinit var tvProgress: TextView
    private lateinit var btnUpdateAction: MaterialButton
    private lateinit var btnRecharge: MaterialButton
    private lateinit var btnAccount: MaterialButton
    private lateinit var tvAccountStatus: TextView

    private lateinit var tvQrBrightnessValue: TextView
    private lateinit var tvQrLaunchValue: TextView
    private lateinit var tvBackModeValue: TextView

    private val downloadListener = object : ApkUpdateDownloader.Listener {
        override fun onProgress(bytes: Long, total: Long) {
            val release = latestRelease ?: return
            val size = if (total > 0) total else release.apkSize
            val now = System.currentTimeMillis()
            if (lastProgressTime > 0L && now > lastProgressTime) {
                val speed = (bytes - lastProgressBytes) * 1000.0 / (now - lastProgressTime)
                speedEma = if (speedEma == 0.0) speed else speedEma * 0.7 + speed * 0.3
            }
            lastProgressBytes = bytes
            lastProgressTime = now

            if (size > 0) {
                progressDownload.isIndeterminate = false
                progressDownload.progress = ((bytes * 100) / size).toInt().coerceIn(0, 100)
            } else {
                progressDownload.isIndeterminate = true
            }
            tvProgress.text = buildString {
                if (size > 0) {
                    append("${(bytes * 100 / size).coerceAtMost(100)}% · ")
                    append("${formatBytes(bytes)} / ${formatBytes(size)}")
                } else {
                    append(formatBytes(bytes))
                }
                if (speedEma > 0) append(" · ${formatBytes(speedEma.toLong())}/s")
            }
        }

        override fun onCompleted(apkFile: File) {
            uiState = UpdateUiState.DOWNLOADED
            renderUpdateUi()
            if (!isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                installApk()
            }
        }

        override fun onFailed(message: String) {
            lastMessage = message
            uiState = UpdateUiState.FAILED
            renderUpdateUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootSettingsLayout)) { view, insets ->
            val statusBarInsets = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBarInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            findViewById<View>(R.id.toolbarSettings).updatePadding(top = statusBarInsets.top)
            view.updatePadding(bottom = navBarInsets.bottom)
            insets
        }

        findViewById<MaterialToolbar>(R.id.toolbarSettings).setNavigationOnClickListener {
            finish()
        }

        settings = AppSettings(this)

        // 账号卡片
        tvAccountStatus = findViewById(R.id.tvAccountStatus)
        btnRecharge = findViewById(R.id.btnRecharge)
        btnRecharge.setOnClickListener {
            startActivity(Intent(this, RechargeActivity::class.java))
        }
        btnAccount = findViewById(R.id.btnSwitchAccount)
        btnAccount.setOnClickListener { confirmAccountAction() }
        findViewById<ImageButton>(R.id.btnHelpAccount).setOnClickListener {
            showHelpDialog(R.string.help_credential_title, R.string.help_credential_message)
        }

        // 偏好设置分段行:统一点击弹出 BottomSheet
        tvQrBrightnessValue = findViewById(R.id.tvQrBrightnessValue)
        tvQrLaunchValue = findViewById(R.id.tvQrLaunchValue)
        tvBackModeValue = findViewById(R.id.tvBackModeValue)

        findViewById<View>(R.id.rowQrBrightness).setOnClickListener { openQrBrightnessSheet() }
        findViewById<View>(R.id.rowQrLaunch).setOnClickListener { openQrLaunchSheet() }
        findViewById<View>(R.id.rowBackMode).setOnClickListener { openBackModeSheet() }
        renderPreferenceValues()

        currentVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
        findViewById<TextView>(R.id.tvVersion).text = getString(R.string.settings_version, currentVersion)

        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        tvChangelog = findViewById(R.id.tvChangelog)
        progressDownload = findViewById(R.id.progressDownload)
        tvProgress = findViewById(R.id.tvProgress)
        btnUpdateAction = findViewById(R.id.btnUpdateAction)

        downloader = ApkUpdateDownloader(this)
        btnCheckUpdate.setOnClickListener { checkForUpdate() }
        btnUpdateAction.setOnClickListener {
            when (uiState) {
                UpdateUiState.AVAILABLE, UpdateUiState.PAUSED, UpdateUiState.FAILED -> startDownload()
                UpdateUiState.DOWNLOADING -> pauseDownload()
                UpdateUiState.DOWNLOADED -> installApk()
                else -> Unit
            }
        }
    }

    private fun renderPreferenceValues() {
        tvQrBrightnessValue.text = getString(
            when (settings.qrBrightnessMode) {
                QrBrightnessMode.FULL -> R.string.qr_brightness_full
                QrBrightnessMode.HDR -> R.string.qr_brightness_hdr
                QrBrightnessMode.SYSTEM -> R.string.qr_brightness_system
            }
        )
        tvQrLaunchValue.text = getString(
            if (settings.qrShowOnLaunch) R.string.qr_launch_show else R.string.qr_launch_hide
        )
        tvBackModeValue.text = getString(
            if (settings.backPressMode == BackPressMode.DOUBLE) {
                R.string.settings_back_double
            } else {
                R.string.settings_back_single
            }
        )
    }

    private fun openQrBrightnessSheet() {
        val modes = listOf(QrBrightnessMode.FULL, QrBrightnessMode.HDR, QrBrightnessMode.SYSTEM)
        val options = listOf(
            SheetOption(getString(R.string.qr_brightness_full), getString(R.string.qr_brightness_full_desc)),
            SheetOption(getString(R.string.qr_brightness_hdr), getString(R.string.qr_brightness_hdr_desc)),
            SheetOption(getString(R.string.qr_brightness_system), getString(R.string.qr_brightness_system_desc)),
        )
        val currentIdx = modes.indexOf(settings.qrBrightnessMode).coerceAtLeast(0)
        showOptionPickerSheet(
            title = getString(R.string.settings_qr_brightness_mode),
            options = options,
            selectedIndex = currentIdx,
            helpTitleRes = R.string.help_qr_brightness_title,
            helpMessageRes = R.string.help_qr_brightness_message,
        ) { index ->
            settings.qrBrightnessMode = modes[index]
            Log.i(TAG, "二维码高亮方式切换为: ${options[index].title}")
            renderPreferenceValues()
        }
    }

    private fun openQrLaunchSheet() {
        val options = listOf(
            SheetOption(getString(R.string.qr_launch_show), getString(R.string.qr_launch_show_desc)),
            SheetOption(getString(R.string.qr_launch_hide), getString(R.string.qr_launch_hide_desc)),
        )
        val currentIdx = if (settings.qrShowOnLaunch) 0 else 1
        showOptionPickerSheet(
            title = getString(R.string.settings_qr_launch_visibility),
            options = options,
            selectedIndex = currentIdx,
            helpTitleRes = R.string.help_qr_launch_title,
            helpMessageRes = R.string.help_qr_launch_message,
        ) { index ->
            settings.qrShowOnLaunch = index == 0
            Log.i(TAG, "开屏二维码显示切换为: ${options[index].title}")
            renderPreferenceValues()
        }
    }

    private fun openBackModeSheet() {
        // 推荐的双击防误触排在首位，与设计稿一致
        val modes = listOf(BackPressMode.DOUBLE, BackPressMode.SINGLE)
        val options = listOf(
            SheetOption(getString(R.string.settings_back_double), getString(R.string.settings_back_double_desc)),
            SheetOption(getString(R.string.settings_back_single), getString(R.string.settings_back_single_desc)),
        )
        val currentIdx = modes.indexOf(settings.backPressMode).coerceAtLeast(0)
        showOptionPickerSheet(
            title = getString(R.string.settings_back_mode),
            options = options,
            selectedIndex = currentIdx,
            helpTitleRes = R.string.help_back_mode_title,
            helpMessageRes = R.string.help_back_mode_message,
        ) { index ->
            settings.backPressMode = modes[index]
            Log.i(TAG, "返回退出方式切换为: ${options[index].title}")
            renderPreferenceValues()
        }
    }

    private fun showOptionPickerSheet(
        title: String,
        options: List<SheetOption>,
        selectedIndex: Int,
        helpTitleRes: Int,
        helpMessageRes: Int,
        onSelected: (Int) -> Unit,
    ) {
        val dialog = BottomSheetDialog(this)
        val inflater = LayoutInflater.from(this)
        val contentView = inflater.inflate(
            R.layout.bottom_sheet_option_picker,
            findViewById<ViewGroup>(android.R.id.content),
            false,
        )

        contentView.findViewById<TextView>(R.id.tvSheetTitle).text = title
        contentView.findViewById<ImageButton>(R.id.btnSheetHelp).setOnClickListener {
            showHelpDialog(helpTitleRes, helpMessageRes)
        }

        val container = contentView.findViewById<LinearLayout>(R.id.containerSheetOptions)
        val gapPx = (4 * resources.displayMetrics.density).toInt()
        options.forEachIndexed { index, option ->
            val itemView = inflater.inflate(R.layout.item_sheet_option, container, false) as MaterialCardView
            val shapeStyleRes = when {
                options.size == 1 -> R.style.ShapeAppearance_Ecode_SheetOption_Single
                index == 0 -> R.style.ShapeAppearance_Ecode_SheetOption_Top
                index == options.lastIndex -> R.style.ShapeAppearance_Ecode_SheetOption_Bottom
                else -> R.style.ShapeAppearance_Ecode_SheetOption_Middle
            }
            itemView.shapeAppearanceModel = ShapeAppearanceModel.builder(this, 0, shapeStyleRes).build()
            if (index < options.lastIndex) {
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = gapPx
                }
                itemView.layoutParams = params
            }

            val selected = index == selectedIndex
            val tvTitle = itemView.findViewById<TextView>(R.id.tvOptionTitle)
            val tvSubtitle = itemView.findViewById<TextView>(R.id.tvOptionSubtitle)
            val ivCheck = itemView.findViewById<ImageView>(R.id.ivOptionCheck)

            tvTitle.text = option.title
            tvSubtitle.text = option.subtitle

            if (selected) {
                itemView.setCardBackgroundColor(getColor(R.color.md_theme_primary_container))
                tvTitle.setTextColor(getColor(R.color.md_theme_on_primary_container))
                tvTitle.setTypeface(null, Typeface.BOLD)
                ivCheck.visibility = View.VISIBLE
            } else {
                itemView.setCardBackgroundColor(getColor(R.color.quiet_well))
                tvTitle.setTextColor(getColor(R.color.md_theme_on_surface))
                tvTitle.setTypeface(null, Typeface.NORMAL)
                ivCheck.visibility = View.INVISIBLE
            }

            itemView.setOnClickListener {
                onSelected(index)
                dialog.dismiss()
            }
            container.addView(itemView)
        }

        dialog.setContentView(contentView)
        dialog.show()
    }

    private fun showHelpDialog(titleRes: Int, messageRes: Int) {
        MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setMessage(messageRes)
            .setPositiveButton(R.string.help_action_got_it, null)
            .show()
    }

    /**
     * 账号按钮 = 登录 / 切换账号。**切换账号是唯一会"清除所有"的动作**:会话 cookie 与
     * 已保存的账号密码一起清掉,所以它是真正换一个人的出口。
     */
    private fun confirmAccountAction() {
        if (!WebViewCookieJar.hasEcodeSession()) {
            startActivity(Intent(this, LoginActivity::class.java))
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.switch_account_confirm_title)
            .setMessage(R.string.switch_account_confirm_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.settings_switch_account) { _, _ ->
                Log.i(TAG, "切换账号:清除全部会话与已保存的账号密码")
                WebViewCookieJar.clearAll()
                CredentialStore(this).clear()
                startActivity(Intent(this, LoginActivity::class.java))
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        ApkInstaller.resumePendingInstall(this)
        renderAccountState()
    }

    /**
     * 账号卡片:(登录状态与自动续期状态) + 操作按钮。
     * 已登录且已存账号时直接以绿色显示学号(对齐精简设计稿);未开启自动续期或未登录时补充状态与原因。
     */
    private fun renderAccountState() {
        val loggedIn = WebViewCookieJar.hasEcodeSession()
        val store = CredentialStore(this)
        val creds = store.load()
        val autoRenew = creds != null
        val savedUser = creds?.username ?: store.username()

        tvAccountStatus.text = when {
            loggedIn && autoRenew && !savedUser.isNullOrBlank() -> savedUser
            loggedIn -> getString(
                R.string.account_status,
                getString(R.string.account_logged_in),
                getString(R.string.account_auto_renew_off),
            )
            autoRenew -> {
                val loginText = getString(R.string.account_not_logged_in)
                val renewText = getString(R.string.account_auto_renew_on, savedUser.orEmpty())
                val reason = autoRenewFailureReason()
                if (reason == null) {
                    getString(R.string.account_status, loginText, renewText)
                } else {
                    getString(R.string.account_status_with_reason, loginText, renewText, reason)
                }
            }
            else -> getString(R.string.account_not_logged_in)
        }

        tvAccountStatus.setTextColor(
            getColor(if (loggedIn) R.color.status_pill_text else R.color.md_theme_on_surface_variant)
        )

        btnRecharge.isEnabled = loggedIn
        btnRecharge.alpha = if (loggedIn) 1.0f else 0.45f
        btnAccount.text = getString(
            if (loggedIn) R.string.settings_switch_account else R.string.settings_login
        )
    }

    private fun autoRenewFailureReason(): String? = when (SilentLogin.lastOutcome(this)) {
        "needSecondFactor" -> getString(R.string.auto_renew_last_need_sms)
        "rejected" -> getString(R.string.auto_renew_last_rejected)
        else -> null
    }

    override fun onDestroy() {
        if (::downloader.isInitialized) downloader.cancel()
        super.onDestroy()
    }

    private fun checkForUpdate() {
        uiState = UpdateUiState.CHECKING
        renderUpdateUi()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val result = UpdateChecker().check(currentVersion)
                withContext(Dispatchers.Main) {
                    when (result) {
                        is UpdateCheckResult.UpToDate -> {
                            latestRelease = null
                            ApkUpdateDownloader.cleanupExcept(this@SettingsActivity, null)
                            uiState = UpdateUiState.UP_TO_DATE
                        }
                        is UpdateCheckResult.Available -> {
                            latestRelease = result.release
                            ApkUpdateDownloader.cleanupExcept(this@SettingsActivity, result.release.versionName)
                            uiState = if (findReadyApk(result.release) != null) {
                                UpdateUiState.DOWNLOADED
                            } else {
                                UpdateUiState.AVAILABLE
                            }
                        }
                    }
                    renderUpdateUi()
                }
            } catch (e: Exception) {
                lastMessage = e.message ?: e.javaClass.simpleName
                withContext(Dispatchers.Main) {
                    uiState = UpdateUiState.CHECK_FAILED
                    renderUpdateUi()
                }
            }
        }
    }

    private fun startDownload() {
        val release = latestRelease ?: return
        speedEma = 0.0
        lastProgressBytes = 0L
        lastProgressTime = 0L
        uiState = UpdateUiState.DOWNLOADING
        renderUpdateUi()
        lifecycleScope.launch(Dispatchers.IO) {
            downloader.download(release, downloadListener)
        }
    }

    private fun pauseDownload() {
        downloader.cancel()
        uiState = UpdateUiState.PAUSED
        renderUpdateUi()
    }

    private fun installApk() {
        val release = latestRelease ?: return
        val apk = findReadyApk(release) ?: run {
            uiState = UpdateUiState.AVAILABLE
            renderUpdateUi()
            return
        }
        ApkInstaller.install(this, apk)
    }

    private fun findReadyApk(release: ReleaseInfo): File? {
        val apk = ApkUpdateDownloader.downloadedApk(this, release.versionName)
        if (!apk.exists()) return null
        if (release.apkSize > 0 && apk.length() != release.apkSize) {
            apk.delete()
            return null
        }
        return apk
    }

    private fun styleUpdateActionButton(bgColorRes: Int, fgColorRes: Int) {
        btnUpdateAction.backgroundTintList = ColorStateList.valueOf(getColor(bgColorRes))
        btnUpdateAction.setTextColor(getColor(fgColorRes))
    }

    private fun renderUpdateUi() {
        val release = latestRelease
        btnCheckUpdate.isEnabled = uiState != UpdateUiState.CHECKING &&
            uiState != UpdateUiState.DOWNLOADING

        fun showStatus(text: String, colorRes: Int = R.color.md_theme_on_surface) {
            tvUpdateStatus.visibility = View.VISIBLE
            tvUpdateStatus.setTextColor(getColor(colorRes))
            tvUpdateStatus.text = text
        }
        fun hideStatus() {
            tvUpdateStatus.visibility = View.GONE
        }

        when (uiState) {
            UpdateUiState.IDLE -> {
                hideStatus()
                tvChangelog.visibility = View.GONE
                progressDownload.visibility = View.GONE
                tvProgress.visibility = View.GONE
                btnUpdateAction.visibility = View.GONE
            }
            UpdateUiState.CHECKING -> {
                showStatus(getString(R.string.update_checking), R.color.md_theme_on_surface_variant)
                tvChangelog.visibility = View.GONE
                progressDownload.visibility = View.GONE
                tvProgress.visibility = View.GONE
                btnUpdateAction.visibility = View.GONE
            }
            UpdateUiState.CHECK_FAILED -> {
                showStatus(getString(R.string.update_check_failed, lastMessage), R.color.error_pill_text)
                tvChangelog.visibility = View.GONE
                progressDownload.visibility = View.GONE
                tvProgress.visibility = View.GONE
                btnUpdateAction.visibility = View.GONE
            }
            UpdateUiState.UP_TO_DATE -> {
                showStatus(getString(R.string.update_up_to_date, currentVersion), R.color.md_theme_on_surface_variant)
                tvChangelog.visibility = View.GONE
                progressDownload.visibility = View.GONE
                tvProgress.visibility = View.GONE
                btnUpdateAction.visibility = View.GONE
            }
            UpdateUiState.AVAILABLE -> {
                showStatus(release.availableText())
                tvChangelog.visibility = if (release?.notes != null) View.VISIBLE else View.GONE
                tvChangelog.text = release?.notes
                progressDownload.visibility = View.GONE
                tvProgress.visibility = View.GONE
                btnUpdateAction.visibility = View.VISIBLE
                styleUpdateActionButton(R.color.md_theme_primary, R.color.md_theme_on_primary)
                val hasPartial = release != null &&
                    ApkUpdateDownloader.partialFile(this, release.versionName).exists()
                btnUpdateAction.text = getString(
                    if (hasPartial) R.string.update_resume else R.string.update_download
                )
            }
            UpdateUiState.DOWNLOADING -> {
                showStatus(release.availableText())
                tvChangelog.visibility = if (release?.notes != null) View.VISIBLE else View.GONE
                tvChangelog.text = release?.notes
                progressDownload.visibility = View.VISIBLE
                progressDownload.isIndeterminate = true
                tvProgress.visibility = View.VISIBLE
                tvProgress.text = formatBytes(0)
                btnUpdateAction.visibility = View.VISIBLE
                styleUpdateActionButton(R.color.md_theme_primary_container, R.color.md_theme_on_primary_container)
                btnUpdateAction.text = getString(R.string.update_pause)
            }
            UpdateUiState.PAUSED -> {
                showStatus(
                    getString(
                        R.string.update_paused,
                        formatBytes(release?.let { partialProgressBytes(it) } ?: 0L),
                    )
                )
                tvChangelog.visibility = View.GONE
                renderStaticProgress()
                btnUpdateAction.visibility = View.VISIBLE
                styleUpdateActionButton(R.color.md_theme_primary, R.color.md_theme_on_primary)
                btnUpdateAction.text = getString(R.string.update_resume)
            }
            UpdateUiState.FAILED -> {
                showStatus(getString(R.string.update_download_failed, lastMessage), R.color.error_pill_text)
                tvChangelog.visibility = View.GONE
                renderStaticProgress()
                btnUpdateAction.visibility = View.VISIBLE
                styleUpdateActionButton(R.color.md_theme_primary, R.color.md_theme_on_primary)
                btnUpdateAction.text = getString(R.string.update_resume)
            }
            UpdateUiState.DOWNLOADED -> {
                showStatus(
                    getString(R.string.update_downloaded, release?.versionName ?: currentVersion),
                    R.color.status_pill_text,
                )
                tvChangelog.visibility = View.GONE
                progressDownload.visibility = View.GONE
                tvProgress.visibility = View.GONE
                btnUpdateAction.visibility = View.VISIBLE
                styleUpdateActionButton(R.color.status_pill_text, R.color.md_theme_on_primary)
                btnUpdateAction.text = getString(R.string.update_install)
            }
        }
    }

    private fun renderStaticProgress() {
        val release = latestRelease
        val bytes = release?.let { partialProgressBytes(it) } ?: 0L
        val size = release?.apkSize ?: 0L
        progressDownload.visibility = View.VISIBLE
        tvProgress.visibility = View.VISIBLE
        if (size > 0) {
            progressDownload.isIndeterminate = false
            progressDownload.progress = ((bytes * 100) / size).toInt().coerceIn(0, 100)
            tvProgress.text = "${(bytes * 100 / size).coerceAtMost(100)}% · ${formatBytes(bytes)} / ${formatBytes(size)}"
        } else {
            tvProgress.text = formatBytes(bytes)
        }
    }

    private fun partialProgressBytes(release: ReleaseInfo): Long =
        ApkUpdateDownloader.partialFile(this, release.versionName)
            .takeIf { it.exists() }?.length() ?: 0L

    private fun ReleaseInfo?.availableText(): String {
        if (this == null) return ""
        return if (apkSize > 0) {
            getString(R.string.update_available, versionName, formatBytes(apkSize))
        } else {
            getString(R.string.update_available, versionName, "未知大小")
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1 shl 20 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1 shl 10 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

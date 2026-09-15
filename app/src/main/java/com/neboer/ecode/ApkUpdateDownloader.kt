package com.neboer.ecode

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * APK 更新包下载器:
 * - **GitHub 直连优先**:连接/读取都用 5 秒超时,吃住"5 秒内没有返回"这件事;直连不行才
 *   对镜像并发测速,按延迟从快到慢依次兜底,某个源中途失败会换下一个源并带着已下载字节继续
 * - 通过 HTTP Range 实现断点续传,.part 临时文件持久在应用外部私有目录,
 *   App 重启后再次下载同一版本会自动接着下
 * - 进度回调统一投递到主线程,做了节流(约 150ms 一次)
 *
 * 下载必须由调用方在自己的 IO 协程里执行(本类方法阻塞),离开设置页时
 * 随 Activity 生命周期取消,已下载部分保留,下次"继续下载"。
 */
class ApkUpdateDownloader(private val context: Context) {

    interface Listener {
        /** bytes: 已下载总字节, total: 总字节(未知时 -1) */
        fun onProgress(bytes: Long, total: Long)

        fun onCompleted(apkFile: File)

        /** 失败后 .part 保留,再次调用 download 即断点续传 */
        fun onFailed(message: String)
    }

    companion object {
        private const val TAG = "ApkUpdateDownloader"
        private const val UPDATE_DIR = "update"
        private const val FILE_PREFIX = "Ecode-"
        private const val APK_SUFFIX = ".apk"
        private const val PART_SUFFIX = ".part"
        private const val PROGRESS_INTERVAL_MS = 150L

        fun updateDir(context: Context): File =
            File(context.getExternalFilesDir(null), UPDATE_DIR).apply { mkdirs() }

        /** 正在下载的临时文件 */
        fun partialFile(context: Context, versionName: String): File =
            File(updateDir(context), partName(versionName))

        /** 下载完成的安装包 */
        fun downloadedApk(context: Context, versionName: String): File =
            File(updateDir(context), apkName(versionName))

        private fun apkName(versionName: String): String = "$FILE_PREFIX$versionName$APK_SUFFIX"

        private fun partName(versionName: String): String = apkName(versionName) + PART_SUFFIX

        /** 从 "Ecode-版本.apk" 或 "Ecode-版本.apk.part" 反解出版本号,不是我们的文件则 null */
        private fun versionOf(fileName: String): String? {
            if (!fileName.startsWith(FILE_PREFIX)) return null
            val version = fileName.removePrefix(FILE_PREFIX)
                .removeSuffix(PART_SUFFIX)
                .removeSuffix(APK_SUFFIX)
            return version.takeIf { UpdateChecker.parseVersion(it) != null }
        }

        /**
         * 清理不属于指定版本的残留安装包/临时文件(新版本发布后旧文件就没用了)。
         * 传入 null 时清理全部。
         */
        fun cleanupExcept(context: Context, versionName: String?) {
            val files = updateDir(context).listFiles() ?: return
            for (f in files) {
                val keep = versionName != null &&
                    (f.name == apkName(versionName) || f.name == partName(versionName))
                if (!keep && f.name.startsWith(FILE_PREFIX)) {
                    f.delete()
                    Log.i(TAG, "清理旧更新包: ${f.name}")
                }
            }
        }

        /**
         * 启动时清掉"已经装进手机里"的更新包。
         *
         * 装成功的那一刻删不了:系统提交安装前会先杀掉目标应用(我们要被顶上来的那份替换掉),
         * 没有任何代码有机会跑;而"把包交给安装器就删"又会毁掉"进了安装流程又退出来、再点一次
         * 复用本地包"这条路。所以退到更新之后的**第一次启动** —— 此时运行版本已经不新于那个包,
         * 它彻底没用了。
         *
         * 判据是"不新于当前运行版本"而不是"等于":顺手把更早的残留一起收掉。正在待装的新版本包
         * **新于**当前版本,永远不会被误删 —— 这也是"安装器还开着、应用却已被重启"那个场景的
         * 安全边界。当前版本读不到时什么都不删。
         */
        fun cleanupInstalled(context: Context) {
            val current = installedVersionName(context) ?: return
            for (f in updateDir(context).listFiles() ?: return) {
                val version = versionOf(f.name) ?: continue
                if (UpdateChecker.isNewer(version, current)) continue
                if (f.delete()) Log.i(TAG, "已是 $current 版本,清理更新包: ${f.name}")
            }
        }

        /** 当前运行的 versionName(读不到返回 null,调用方按"什么都不删"处理) */
        private fun installedVersionName(context: Context): String? = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (e: Exception) {
            Log.w(TAG, "读取当前版本失败: ${e.message}")
            null
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 直连专用:5 秒内没有响应就当作直连走不通(镜像用它没有意义,镜像本来就慢) */
    private val directHttp = UpdateChecker.newDirectClient()

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeCall: okhttp3.Call? = null

    @Volatile
    private var cancelled = false

    /** 阻塞下载,直到完成、失败或被 cancel()。在 IO 线程调用。 */
    fun download(release: ReleaseInfo, listener: Listener) {
        cancelled = false
        val partFile = partialFile(context, release.versionName)
        var lastError: String = "未知错误"

        // 1) 先试 GitHub 直连:5 秒内没有响应就视为直连不可用(directHttp 的连接/读取都是 5s)
        try {
            if (downloadFrom("", release, partFile, listener, directHttp)) return
        } catch (e: Exception) {
            if (cancelled) return
            lastError = e.message ?: e.javaClass.simpleName
            Log.i(TAG, "GitHub 直连下载失败: $lastError,转镜像测速")
        }

        // 2) 直连不行:镜像并发测速,最快的最先试,其余按同一顺序兜底(每个失败都续传下一个)
        for (source in UpdateChecker.orderedProxies(release.apkUrl)) {
            if (cancelled) return
            try {
                if (downloadFrom(source, release, partFile, listener, client)) return
            } catch (e: Exception) {
                if (cancelled) return
                lastError = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "镜像 $source 下载失败: $lastError,换下一个源继续")
            }
        }
        if (cancelled) return
        Log.e(TAG, "直连与所有镜像均下载失败: $lastError")
        mainHandler.post { listener.onFailed(lastError) }
    }

    /** 暂停/放弃当前下载,已下载部分保留可续传 */
    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    /** 单源下载,返回 true 表示完成;抛异常表示该源失败(换源续传) */
    private fun downloadFrom(
        sourcePrefix: String,
        release: ReleaseInfo,
        partFile: File,
        listener: Listener,
        http: OkHttpClient,
    ): Boolean {
        val resumedBytes = if (partFile.exists()) partFile.length() else 0L
        val request = Request.Builder()
            .url(sourcePrefix + release.apkUrl)
            .header("Range", "bytes=$resumedBytes-")
            // 避免 OkHttp 透明 gzip 干扰 content-length/进度计算
            .header("Accept-Encoding", "identity")
            .build()
        val call = http.newCall(request)
        activeCall = call
        call.execute().use { resp ->
            when {
                // 206 Partial Content:服务器支持断点,直接接着写
                resp.code == 206 -> Unit
                // 服务器不支持 Range,忽略已下载部分从头来
                resp.code == 200 -> {
                    if (resumedBytes > 0L) {
                        Log.i(TAG, "源不支持断点续传(HTTP 200),从头下载")
                        partFile.delete()
                    }
                    partFile.parentFile?.mkdirs()
                    partFile.createNewFile()
                }
                // 416 Range Not Satisfiable:本地文件大小不匹配远端,放弃续传从头下
                resp.code == 416 -> {
                    Log.w(TAG, "续传起点不被接受(HTTP 416),删除 .part 从头下载")
                    partFile.delete()
                    throw IOException("续传失效,重试将重新下载")
                }
                else -> throw IOException("HTTP ${resp.code}")
            }

            val body = resp.body ?: throw IOException("响应体为空")
            // 总大小:206 从 Content-Range 尾段取,200 从 Content-Length 取
            val total = if (resp.code == 206) {
                resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
            } else {
                body.contentLength().takeIf { it >= 0 } ?: -1L
            }

            var bytesDone = if (resp.code == 206) resumedBytes else 0L
            var lastReportAt = 0L
            val buf = ByteArray(64 * 1024)
            // 206 追加写(断点续传),200 覆盖写
            val append = resp.code == 206
            body.byteStream().use { input ->
                BufferedOutputStream(
                    java.io.FileOutputStream(partFile, append), buf.size
                ).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        bytesDone += n
                        val now = System.currentTimeMillis()
                        if (now - lastReportAt >= PROGRESS_INTERVAL_MS) {
                            lastReportAt = now
                            val done = bytesDone
                            mainHandler.post { listener.onProgress(done, total) }
                        }
                    }
                }
            }
            // 流提前结束但没到总大小:连接被截断,视为失败(可换源/续传)
            if (total > 0 && bytesDone < total) {
                throw IOException("连接中断($bytesDone/$total)")
            }

            // 大小校验通过,落为正式 APK 文件
            val target = downloadedApk(context, release.versionName)
            if (target.exists()) target.delete()
            if (!partFile.renameTo(target)) {
                throw IOException("文件重命名失败")
            }
            mainHandler.post { listener.onCompleted(target) }
            Log.i(TAG, "下载完成: ${target.name} ($bytesDone 字节)")
            return true
        }
    }
}

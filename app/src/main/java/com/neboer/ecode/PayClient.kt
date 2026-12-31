package com.neboer.ecode

import android.util.Log
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 校园卡充值支付方式。
 *
 * 通道编码直接来自 pay.neu.edu.cn 的两份官方前端脚本:
 * - H5 端(`/plugin/common/h5/cn/order/selectpaytype.js`):
 *   支付宝 paytype=01, payways=0102;微信 WAP paytype=03, payways=0203, tradetype=WAP
 * - PC 扫码端(`/plugin/common/pc/cn/order/selectpaytype.js`):
 *   支付宝 payType=01, payways=0101;微信 Native payType=03, payways=0204
 */
enum class PayMethod(
    val payType: String,
    val h5PayWays: String,
    val h5TradeType: String,
    val pcPayWays: String,
) {
    ALIPAY(
        payType = "01",
        h5PayWays = "0102",
        h5TradeType = "",
        pcPayWays = "0101",
    ),
    WECHAT(
        payType = "03",
        h5PayWays = "0203",
        h5TradeType = "WAP",
        pcPayWays = "0204",
    ),
}

/** 建单成功后的订单信息 */
data class RechargeOrder(
    val id: Long,
    val orderNo: String,
    val amountFen: Long,
) {
    val amountYuan: String
        get() = String.format(Locale.US, "%.2f", amountFen / 100.0)
}

/** 充值建单结果 */
sealed class CreateOrderResult {
    data class Success(val order: RechargeOrder) : CreateOrderResult()
    data object NeedLogin : CreateOrderResult()
    data class Failed(val message: String) : CreateOrderResult()
}

/** H5 支付提交结果:直接拿到跳转 URL,或拿到需要交给 WebView 渲染/提交的 HTML */
sealed class H5PayResult {
    data class Redirect(val url: String) : H5PayResult()
    data class Html(val html: String, val baseUrl: String) : H5PayResult()
    data object NeedLogin : H5PayResult()
    data class Failed(val message: String) : H5PayResult()
}

/** PC 扫码兜底结果 */
sealed class PcPayResult {
    data class WeChatQr(val qrContent: String) : PcPayResult()
    data class Html(val html: String, val baseUrl: String) : PcPayResult()
    data object NeedLogin : PcPayResult()
    data class Failed(val message: String) : PcPayResult()
}

/** 查单结果 */
sealed class OrderQueryResult {
    data object Paid : OrderQueryResult()
    data class Unpaid(val payFlag: String) : OrderQueryResult()
    data object NeedLogin : OrderQueryResult()
    data class Failed(val message: String) : OrderQueryResult()
}

/**
 * 东北大学缴费服务大厅(`pay.neu.edu.cn`)客户端。
 *
 * 复用 [AppHttp.client] 的 [WebViewCookieJar],与主界面/门户共享同一份 `CASTGC`。
 * 会话建立走官方门户点击“缴费服务大厅”时的 SSO 入口 `https://pay.neu.edu.cn/drCasLogin`。
 */
class PayClient(
    private val client: OkHttpClient,
) {
    companion object {
        private const val TAG = "PayClient"
        const val PAY_ORIGIN = "https://pay.neu.edu.cn"
        const val PAY_HOST = "pay.neu.edu.cn"
        private const val CAS_HOST = "pass.neu.edu.cn"
        private const val CAS_LOGIN_ENTRY_URL = "$PAY_ORIGIN/drCasLogin"
        private const val CHECK_PRO_URL = "$PAY_ORIGIN/checkProCouldPay?id=264"
        private const val CREATE_ORDER_URL = "$PAY_ORIGIN/scardRechargeCreateOrder"
        private const val H5_ONLINE_PAY_URL = "$PAY_ORIGIN/h5onlinepay"
        private const val PC_ONLINE_PAY_URL = "$PAY_ORIGIN/onlinepay"
        private const val QUERY_ORDER_LIST_URL = "$PAY_ORIGIN/queryOrderList"

        private const val SCARD_PROJECT_ID = "264"
        private const val SCARD_FACTORY_CODE = "Z006"
        private const val RECHARGE_SELF = "1"
    }

    private val cas = CasAuthClient(client)

    /** 串行化 drCasLogin 换票,避免查单轮询与手动操作并发改写 pay.neu.edu.cn 的 JSESSIONID */
    private val sessionLock = ReentrantLock()

    @Volatile
    private var sessionGeneration = 0L

    private val noRedirectClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val followClient = client.newBuilder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 检查当前会话并创建本人校园卡充值订单 */
    fun createRechargeOrder(amountText: String): CreateOrderResult {
        return try {
            when (val ready = ensureSessionAndCheckProject()) {
                SessionCheck.Ready -> Unit
                SessionCheck.NeedLogin -> return CreateOrderResult.NeedLogin
                is SessionCheck.Failed -> return CreateOrderResult.Failed(ready.message)
            }

            val body = FormBody.Builder()
                .add("payAmt", amountText)
                .add("payProjectId", SCARD_PROJECT_ID)
                .add("factorycode", SCARD_FACTORY_CODE)
                .add("rechargeType", RECHARGE_SELF)
                .build()

            val request = Request.Builder()
                .url(CREATE_ORDER_URL)
                .header("User-Agent", UserAgent.current)
                .header("Referer", "$PAY_ORIGIN/scardrecharge51264Z006.html")
                .header("Origin", PAY_ORIGIN)
                .header("X-Requested-With", "XMLHttpRequest")
                .post(body)
                .build()

            followClient.newCall(request).execute().use { resp ->
                if (resp.request.url.host != PAY_HOST) {
                    Log.w(TAG, "建单被重定向到 ${resp.request.url.host},需重新登录")
                    return CreateOrderResult.NeedLogin
                }
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return CreateOrderResult.Failed("创建订单失败（HTTP ${resp.code}）")
                }
                if (!raw.trimStart().startsWith("{")) {
                    Log.w(TAG, "建单返回非 JSON 响应: ${raw.take(120)}")
                    return CreateOrderResult.NeedLogin
                }
                val json = JSONObject(raw)
                val code = json.optString("returncode")
                if (code != "SUCCESS") {
                    if (code == "NOLOGIN") return CreateOrderResult.NeedLogin
                    val msg = json.optString("returnmsg").ifBlank { "创建订单失败" }
                    return CreateOrderResult.Failed(msg)
                }
                val trade = json.getJSONObject("payOrderTrade")
                val id = trade.getLong("id")
                val orderNo = trade.getString("orderno")
                val amountFen = trade.getLong("orderamt")
                Log.i(TAG, "建单成功: id=$id, amtFen=$amountFen")
                CreateOrderResult.Success(RechargeOrder(id = id, orderNo = orderNo, amountFen = amountFen))
            }
        } catch (e: IOException) {
            Log.w(TAG, "建单网络异常", e)
            CreateOrderResult.Failed("网络不可达，请检查网络后重试")
        } catch (e: Exception) {
            Log.e(TAG, "建单解析异常", e)
            CreateOrderResult.Failed("创建订单失败，请稍后重试")
        }
    }

    /** 调用官方 H5 支付端点(`POST /h5onlinepay`),用于直接唤起支付宝 / 微信 App */
    fun submitH5Pay(order: RechargeOrder, method: PayMethod): H5PayResult {
        return submitH5PayOnce(order, method, allowSessionRetry = true)
    }

    private fun submitH5PayOnce(
        order: RechargeOrder,
        method: PayMethod,
        allowSessionRetry: Boolean,
    ): H5PayResult {
        return try {
            val form = FormBody.Builder()
                .add("orderno", order.orderNo)
                .add("orderamt", order.amountYuan)
                .add("paytype", method.payType)
                .add("payways", method.h5PayWays)
                .add("tradetype", method.h5TradeType)
                .add("userip", "")
                .add("mess", "")
                .add("service_type", "")
                .build()

            val request = Request.Builder()
                .url(H5_ONLINE_PAY_URL)
                .header("User-Agent", UserAgent.current)
                .header("Referer", "$PAY_ORIGIN/showPayType25${order.id}.html")
                .header("Origin", PAY_ORIGIN)
                .post(form)
                .build()

            noRedirectClient.newCall(request).execute().use { resp ->
                if (resp.code in 300..399) {
                    val loc = resp.header("Location")
                    if (loc.isNullOrBlank()) {
                        return H5PayResult.Failed("支付跳转地址为空")
                    }
                    val resolved = resp.request.url.resolve(loc)
                    val isAuthRedirect = resolved?.host == CAS_HOST ||
                        (resolved?.host == PAY_HOST && resolved.encodedPath.startsWith("/drCasLogin"))
                    if (isAuthRedirect) {
                        if (allowSessionRetry && tryRenewPaySession() == SessionCheck.Ready) {
                            return submitH5PayOnce(order, method, allowSessionRetry = false)
                        }
                        return H5PayResult.NeedLogin
                    }
                    val abs = resolved?.toString() ?: loc
                    Log.i(TAG, "h5onlinepay 302 -> ${abs.take(80)}")
                    return H5PayResult.Redirect(abs)
                }
                val html = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return H5PayResult.Failed("发起 H5 支付失败（HTTP ${resp.code}）")
                }
                if (html.isBlank()) {
                    return H5PayResult.Failed("服务端未返回支付内容")
                }
                // 检测常见错误提示页（避免把“没有查询到订单信息”等页静默渲染）
                if (html.contains("没有查询到订单信息")) {
                    return H5PayResult.Failed("没有查询到订单信息")
                }
                H5PayResult.Html(html = html, baseUrl = "$PAY_ORIGIN/")
            }
        } catch (e: IOException) {
            Log.w(TAG, "h5onlinepay 网络异常", e)
            H5PayResult.Failed("网络不可达，请稍后重试")
        } catch (e: Exception) {
            Log.e(TAG, "h5onlinepay 异常", e)
            H5PayResult.Failed("发起支付失败，请稍后重试")
        }
    }

    /** 调用 PC 扫码兜底端点(`POST /onlinepay`):微信解析二维码 URL,支付宝返回收银台 HTML */
    fun submitPcQrPay(order: RechargeOrder, method: PayMethod): PcPayResult {
        return submitPcQrPayOnce(order, method, allowSessionRetry = true)
    }

    private fun submitPcQrPayOnce(
        order: RechargeOrder,
        method: PayMethod,
        allowSessionRetry: Boolean,
    ): PcPayResult {
        return try {
            val form = FormBody.Builder()
                .add("orderno", order.orderNo)
                .add("orderamt", order.amountYuan)
                .add("mess", "")
                .add("payType", method.payType)
                .add("payways", method.pcPayWays)
                .add("service_type", "")
                .build()

            val request = Request.Builder()
                .url(PC_ONLINE_PAY_URL)
                .header("User-Agent", UserAgent.current)
                .header("Referer", "$PAY_ORIGIN/showPayType25${order.id}.html")
                .header("Origin", PAY_ORIGIN)
                .post(form)
                .build()

            followClient.newCall(request).execute().use { resp ->
                if (resp.request.url.host == CAS_HOST) {
                    Log.w(TAG, "onlinepay 重定向到 CAS,尝试重建 pay 会话")
                    if (allowSessionRetry && tryRenewPaySession() == SessionCheck.Ready) {
                        return submitPcQrPayOnce(order, method, allowSessionRetry = false)
                    }
                    return PcPayResult.NeedLogin
                }
                val html = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return PcPayResult.Failed("获取扫码支付页失败（HTTP ${resp.code}）")
                }
                if (html.contains("没有查询到订单信息")) {
                    return PcPayResult.Failed("没有查询到订单信息")
                }
                if (method == PayMethod.WECHAT) {
                    val doc = Jsoup.parse(html)
                    val msgCode = doc.selectFirst("#msgCode")?.`val`().orEmpty()
                    val urlCode = doc.selectFirst("#urlCode")?.`val`().orEmpty()
                    val weixinMsg = doc.selectFirst("#weixinMessage")?.`val`().orEmpty()
                    return if (msgCode == "SUCCESS" && urlCode.isNotBlank()) {
                        PcPayResult.WeChatQr(urlCode)
                    } else {
                        PcPayResult.Failed(weixinMsg.ifBlank { "未能获取微信支付二维码" })
                    }
                }
                if (html.isBlank()) {
                    return PcPayResult.Failed("未返回支付宝收银台内容")
                }
                PcPayResult.Html(html = html, baseUrl = "$PAY_ORIGIN/")
            }
        } catch (e: IOException) {
            Log.w(TAG, "onlinepay 网络异常", e)
            PcPayResult.Failed("网络不可达，请稍后重试")
        } catch (e: Exception) {
            Log.e(TAG, "onlinepay 异常", e)
            PcPayResult.Failed("获取扫码支付失败，请稍后重试")
        }
    }

    /**
     * 查询订单支付状态(`POST /queryOrderList`,按明文 `orderno` 过滤)。
     *
     * 注:微信扫码页用的 `queryOrderByNo` 需要服务端加密后的 `#tmporderno`,
     * 而订单中心的 `queryOrderList` 直接接受建单返回的明文 `orderno`,
     * 且返回数组 `payOrderList[i].payflag`:`"0"` 未支付 / `"1"` 待支付 / `"2"` 已支付。
     */
    fun queryOrderPaid(orderNo: String): OrderQueryResult {
        return queryOrderPaidOnce(orderNo, allowSessionRetry = true)
    }

    private fun queryOrderPaidOnce(orderNo: String, allowSessionRetry: Boolean): OrderQueryResult {
        return try {
            val form = FormBody.Builder()
                .add("orderno", orderNo)
                .add("payflag", "")
                .add("createbegintime", "")
                .add("createendtime", "")
                .add("payproid", "")
                .add("page", "1")
                .add("pagesize", "10")
                .build()

            val request = Request.Builder()
                .url(QUERY_ORDER_LIST_URL)
                .header("User-Agent", UserAgent.current)
                .header("Referer", "$PAY_ORIGIN/orders.html")
                .header("Origin", PAY_ORIGIN)
                .header("X-Requested-With", "XMLHttpRequest")
                .post(form)
                .build()

            followClient.newCall(request).execute().use { resp ->
                if (resp.request.url.host != PAY_HOST) {
                    if (allowSessionRetry && tryRenewPaySession() == SessionCheck.Ready) {
                        return queryOrderPaidOnce(orderNo, allowSessionRetry = false)
                    }
                    return OrderQueryResult.NeedLogin
                }
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return OrderQueryResult.Failed("查询失败（HTTP ${resp.code}）")
                }
                if (!raw.trimStart().startsWith("{")) {
                    if (allowSessionRetry && tryRenewPaySession() == SessionCheck.Ready) {
                        return queryOrderPaidOnce(orderNo, allowSessionRetry = false)
                    }
                    return OrderQueryResult.NeedLogin
                }
                val json = JSONObject(raw)
                val code = json.optString("returncode")
                if (code != "SUCCESS") {
                    if (code == "NOLOGIN") {
                        if (allowSessionRetry && tryRenewPaySession() == SessionCheck.Ready) {
                            return queryOrderPaidOnce(orderNo, allowSessionRetry = false)
                        }
                        return OrderQueryResult.NeedLogin
                    }
                    Log.w(TAG, "queryOrderList 返回失败: code=$code, body=${raw.take(200)}")
                    val msg = json.optString("returnmsg").ifBlank { "订单查询失败" }
                    return OrderQueryResult.Failed(msg)
                }
                val list = json.optJSONArray("payOrderList")
                    ?: return OrderQueryResult.Unpaid("")
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    if (item.optString("orderno") == orderNo) {
                        val payFlag = item.optString("payflag")
                        Log.i(TAG, "查单结果: orderNo=$orderNo, payflag=$payFlag")
                        return if (payFlag == "2") OrderQueryResult.Paid else OrderQueryResult.Unpaid(payFlag)
                    }
                }
                Log.w(TAG, "queryOrderList 未找到 orderNo=$orderNo (共${list.length()}条)")
                OrderQueryResult.Unpaid("")
            }
        } catch (e: IOException) {
            OrderQueryResult.Failed("网络不可达")
        } catch (e: Exception) {
            Log.w(TAG, "queryOrderList 解析异常", e)
            OrderQueryResult.Failed("订单状态解析失败")
        }
    }

    private sealed class SessionCheck {
        data object Ready : SessionCheck()
        data object NeedLogin : SessionCheck()
        data class Failed(val message: String) : SessionCheck()
    }

    private fun ensureSessionAndCheckProject(): SessionCheck {
        when (val first = checkProject()) {
            SessionCheck.Ready -> return SessionCheck.Ready
            is SessionCheck.Failed -> return first
            SessionCheck.NeedLogin -> Unit
        }
        return tryRenewPaySession()
    }

    private fun tryRenewPaySession(): SessionCheck {
        val genBefore = sessionGeneration
        sessionLock.lock()
        try {
            // 等锁期间另一条请求已成功建好会话时直接复检,避免重复走 drCasLogin 覆盖 JSESSIONID
            if (sessionGeneration != genBefore) {
                when (val existing = checkProject()) {
                    SessionCheck.Ready -> return SessionCheck.Ready
                    is SessionCheck.Failed -> return existing
                    SessionCheck.NeedLogin -> Unit
                }
            }
            if (!WebViewCookieJar.hasCastgc()) {
                Log.w(TAG, "pay 会话无效且 CASTGC 不在,需重新登录")
                return SessionCheck.NeedLogin
            }
            Log.i(TAG, "pay 会话无效,经 drCasLogin 静默换票")
            return try {
                when (cas.establishSession(CAS_LOGIN_ENTRY_URL, PAY_HOST)) {
                    CasAuthClient.Establish.OK -> checkProject().also {
                        if (it == SessionCheck.Ready) sessionGeneration++
                    }
                    CasAuthClient.Establish.NO_TGT -> SessionCheck.NeedLogin
                    CasAuthClient.Establish.ELSEWHERE -> SessionCheck.Failed("缴费大厅登录跳转异常")
                }
            } catch (e: IOException) {
                Log.w(TAG, "drCasLogin 换票网络异常", e)
                SessionCheck.Failed("网络不可达，请检查网络后重试")
            }
        } finally {
            sessionLock.unlock()
        }
    }

    private fun checkProject(): SessionCheck {
        val request = Request.Builder()
            .url(CHECK_PRO_URL)
            .header("User-Agent", UserAgent.current)
            .header("Referer", "$PAY_ORIGIN/portal.html")
            .header("Origin", PAY_ORIGIN)
            .header("X-Requested-With", "XMLHttpRequest")
            .post(FormBody.Builder().build())
            .build()

        return try {
            noRedirectClient.newCall(request).execute().use { resp ->
                if (resp.code in 300..399 || resp.code == 401 || resp.code == 403) {
                    return SessionCheck.NeedLogin
                }
                if (!resp.isSuccessful) {
                    return SessionCheck.Failed("缴费大厅暂时不可用（HTTP ${resp.code}）")
                }
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank() || !raw.trimStart().startsWith("{")) return SessionCheck.NeedLogin
                val json = JSONObject(raw)
                when (json.optString("returncode")) {
                    "SUCCESS" -> SessionCheck.Ready
                    "NOLOGIN" -> SessionCheck.NeedLogin
                    else -> SessionCheck.Failed(json.optString("returnmsg").ifBlank { "当前无法充值校园卡" })
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "checkProCouldPay 网络异常", e)
            SessionCheck.Failed("网络不可达，请检查网络后重试")
        } catch (e: Exception) {
            Log.w(TAG, "checkProCouldPay 解析异常", e)
            SessionCheck.NeedLogin
        }
    }
}

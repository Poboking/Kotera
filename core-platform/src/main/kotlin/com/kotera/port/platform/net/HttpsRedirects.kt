/**
 * C 档：java.net.HttpURLConnection/URI/URL + java.io.IOException，JVM 网络栈。
 *
 * 模块归属 = `:core-platform/jvmMain`（CONTRACT-PLATFORM-SPLIT-A §3.3）：JVM（Android / 桌面）共用的
 * HttpPort 实现面，不再住在 `:mod-runtime`；iOS 侧以 NSURLSession 另写一套同名策略。
 */
package com.kotera.port.platform.net
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URI
import java.net.URL

/**
 * 「HTTPS 逐跳重核」的**唯一实现**：市场取数（`market/MarketFetcher`）与更新链
 * （`UpdateManager` 的清单/下载）共用这一条跟跳循环，谁都不许再各写一套。
 *
 * ## 为什么不能交给 `HttpURLConnection` 自动跟跳
 *
 * `instanceFollowRedirects = true`（缺省）由 JDK 在内部跟跳：中间每一跳的 URL 都不经过
 * 我们的闸，只在 `conn.url` 上暴露**最终**地址。于是「https → http → https」这种链
 * 只看终态是拦不住的 —— 明文那一跳已经带着 UA / `Range` 头出去了。市场取数侧早有这段
 * 结论（`MarketFetcher` 类 KDoc），更新链此前是另一套「先读响应码、再判最终 URL」的
 * 写法，只能保证落点、保证不了过程。两条链现在共用本对象：**每一跳在发请求之前**过
 * [policy]，跳数封顶 [MAX_HOPS]，终态落点再核一次。
 *
 * ## 线程与所有权
 *
 * 阻塞调用线程（与 [HttpURLConnection] 同口径），不建线程池、不引协程。
 * 返回的 [Terminal] 里连接**仍开着**，读完/判完必须由调用方 `disconnect()`；
 * 抛 [RejectedException] 时连接已由本对象断开。
 *
 * 拒绝点只有一处 `throw`（[rejected]）：detekt `ThrowsCount` 口径，与
 * `MarketFetcher.reject` 同一形状 —— 多个出口共用同一构造点，规则才管得住。
 */
object HttpsRedirects {

    /**
     * 跳数上限：与 kojo `market.rs` 的 `MAX_REDIRECTS` 同口径（本源唯一——
     * `MarketContract.MAX_REDIRECTS` 引这里，更新链也引这里）。
     */
    const val MAX_HOPS = 5

    /** 2xx 成功段下界（终态分类的消费者共用这一对，别在调用方各写一遍 200/299）。 */
    const val HTTP_OK_MIN = 200

    /** 2xx 成功段上界。 */
    const val HTTP_OK_MAX = 299

    private const val STATUS_MOVED_PERMANENTLY = 301
    private const val STATUS_FOUND = 302
    private const val STATUS_SEE_OTHER = 303
    private const val STATUS_TEMPORARY_REDIRECT = 307
    private const val STATUS_PERMANENT_REDIRECT = 308

    /** 重定向状态集（301/302/303/307/308）。303 换 GET 对我们无感：两条链都只发 GET。 */
    val REDIRECT_STATUSES: Set<Int> = setOf(
        STATUS_MOVED_PERMANENTLY,
        STATUS_FOUND,
        STATUS_SEE_OTHER,
        STATUS_TEMPORARY_REDIRECT,
        STATUS_PERMANENT_REDIRECT,
    )

    /** 跟跳被拒的原因分类（调用方各自折成自己的失败面/封闭码）。 */
    enum class Kind {
        /** 某一跳的 URL 过不了 [policy]（非 https / 无主机 / 带 userinfo / 主机不在放行表）。 */
        URL_FORBIDDEN,

        /** 跳数超过 [MAX_HOPS]。 */
        TOO_MANY_HOPS,

        /** 重定向响应缺 `Location`（或 Location 解析不出可用 URL）。 */
        MISSING_LOCATION,

        /** 建连 / 读响应头期 IO 失败（含超时、连接被掐）。 */
        REQUEST_FAILED,
    }

    /**
     * 跟跳被拒：`IOException` 子类，于是「只 catch IOException 的既有落盘段」照样接得住，
     * 不会因为多了一层跟跳把异常类型换了口味。
     */
    class RejectedException(val kind: Kind, message: String, cause: IOException? = null) :
        IOException(message, cause)

    /**
     * 终态响应：连接仍开着且 `instanceFollowRedirects` 已置 false，调用方负责 `disconnect()`；
     * [status] 可能非 2xx（分类权在调用方，例如 416 要作废断点）。
     */
    class Terminal(val conn: HttpURLConnection, val url: String, val status: Int)

    /**
     * URL 层的 https 判据（**不含主机白名单**）：`scheme` 必须是 https、必须有主机名、
     * 不许带 userinfo。更新链直接用它；市场取数要额外加主机白名单，自己包一层
     * （见 `MarketFetcher.urlProblem`）。
     *
     * 判式走 [URI] 解析而不是 `startsWith("https://")`：后者会把
     * `https://host@evil/` 这种「看起来是 https」的串放过去。
     *
     * @return null = 放行；否则给人话拒因
     */
    fun httpsProblem(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return "URL 解析失败：$url"
        return when {
            !uri.scheme.equals("https", ignoreCase = true) -> "协议不是 https：$url"
            uri.host.isNullOrEmpty() -> "URL 没有主机名：$url"
            !uri.userInfo.isNullOrEmpty() -> "URL 带 userinfo：$url"
            else -> null
        }
    }

    /**
     * 从 [startUrl] 起手动跟跳，直到拿到非重定向响应。
     *
     * @param open 连接工厂（单测把它指到本地 `HttpServer`，闸照旧核真实 URL 字面）
     * @param configure 每个新连接在发请求之前的装配口（超时、UA、`Range` 等）；本对象
     *   自己负责把 `instanceFollowRedirects` 置 false，调用方不必也不许再打开它
     * @param policy 逐跳闸：null = 放行。缺省是 [httpsProblem]（更新链口径）
     * @throws RejectedException 被拒（[Kind] 分类，message 可直接上屏/入日志）
     */
    fun follow(
        startUrl: String,
        open: (URL) -> HttpURLConnection,
        configure: (HttpURLConnection) -> Unit = {},
        policy: (String) -> String? = ::httpsProblem,
    ): Terminal {
        var current = startUrl
        var hops = 0
        while (true) {
            policy(current)?.let { rejected(Kind.URL_FORBIDDEN, it) }
            val conn = try {
                open(URL(current))
            } catch (e: IOException) {
                rejected(Kind.REQUEST_FAILED, "建立连接失败 $current（${e.message}）", e)
            }
            conn.instanceFollowRedirects = false
            configure(conn)
            val status = try {
                conn.responseCode
            } catch (e: IOException) {
                runCatching { conn.disconnect() }
                rejected(Kind.REQUEST_FAILED, "请求失败 $current（${e.message}）", e)
            }
            if (status !in REDIRECT_STATUSES) {
                // 终态落点再核一次：逐跳闸管「跳」，这一闸管「落点」。
                policy(current)?.let {
                    runCatching { conn.disconnect() }
                    rejected(Kind.URL_FORBIDDEN, "最终 URL 拒绝：$it")
                }
                return Terminal(conn, current, status)
            }
            hops++
            if (hops > MAX_HOPS) {
                runCatching { conn.disconnect() }
                rejected(Kind.TOO_MANY_HOPS, "重定向跳数超过上限 $MAX_HOPS：$current")
            }
            val location = conn.getHeaderField("Location")
            if (location.isNullOrBlank()) {
                runCatching { conn.disconnect() }
                rejected(Kind.MISSING_LOCATION, "重定向缺 Location：$current")
            }
            val next = try {
                URL(URL(current), location).toString()
            } catch (e: MalformedURLException) {
                runCatching { conn.disconnect() }
                rejected(Kind.MISSING_LOCATION, "重定向 Location 解析不出 URL：$location", e)
            }
            runCatching { conn.disconnect() }
            current = next
        }
    }

    /** 拒绝点唯一出口（detekt `ThrowsCount`：整层只有这一处 `throw`）。 */
    private fun rejected(kind: Kind, problem: String, cause: IOException? = null): Nothing =
        throw RejectedException(kind, problem, cause)
}

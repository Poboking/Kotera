package com.kotera.port.core.mod

import com.kotera.port.modapi.KojoRouteContext
import com.kotera.port.modapi.KojoRouteDecision
import com.kotera.port.modapi.KojoRouteHandler
import com.kotera.port.modapi.KojoRouteKind
import com.kotera.port.modapi.KojoRouteRegistration
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.Registration
import com.kotera.port.core.host.TextCase

/**
 * 口上四级回退路由表（FAMILY-READY M2 = CONTRACT-A2-KOJO-ROUTING 实现波；会话级单份，
 * 全链共享，纯 JVM 无静态可变全局；ADR-003 单线程口径下无需加锁）。
 *
 * ## 语义
 *
 * 两条接管轴（作者面 [com.kotera.port.modapi.KojoRouteApi]）：
 * - **角色级**：`charaNo → handler`，命中该角色的全部 `M_KOJO` 前缀派发；
 * - **键级**：`canonicalKey → handler`，命中单个函数键（比角色级具体，同键同派发优先）。
 *
 * 派发解析（[resolve]，O(1) 查表，A2 判据 5）：键级命中优先于角色级；两者皆无 = `null`
 * （直通：① 语料口上函数 → ③ 全局默认框架 → ④ 静默，hooks 照常）。handler 让位 =
 * 放行；接管 = 短路（跳过原函数与 hook 槽）；handler 抛异常 = 该 mod 降级，本次派发按
 * 让位放行并记 WARN（§18.4 注册隔离同口径），原函数与其余 hook 继续。
 *
 * ## 键形状与角色号解析（单源；与语料派发模板族对齐）
 *
 * 语料口上派发键全部 `M_KOJO` 前缀 + `_K<角色号>`（或 `_K<角色号>_<消息号>`）收尾
 * （语料锚 `KOJO_MESSAGE.ERB:17` 的 `TRYCALLFORM M_KOJO%KOJO_NAME%_…_K{NO:TARGET}`）。
 * 角色号 = 键内**最后一个** `_K<数字>` 段（后随 `_数字` 或串尾）——所有派发模板的角色段
 * 都在中缀之后，口上包名中缀里的 `_K16_5` 形段不会干扰。无 `M_KOJO` 前缀或解析不出
 * 角色号的键只有键级路由能命中；`M_KOJO` 前缀是键级接管的资格闸（本表只管口上路由）。
 *
 * ## 关态零成本
 *
 * [hasClaims] 为假（无任何接管）时派发侧连键归一都不做，直接放行——golden 逐字节零变化。
 */
class KojoRouteRegistry {

    /** 失败隔离与四级可观测的日志面（宿主装配时注入；缺省静默，台架自接读数面）。 */
    var logSink: (String) -> Unit = {}

    private data class Claim(val kind: KojoRouteKind, val packageId: String, val handler: KojoRouteHandler)

    private val charaClaims = HashMap<Int, Claim>()
    private val keyClaims = HashMap<String, Claim>()

    /** 是否存在任何接管（派发侧的关态快判；false = 全链直通零成本）。 */
    val hasClaims: Boolean get() = charaClaims.isNotEmpty() || keyClaims.isNotEmpty()

    /**
     * 角色级接管。重复接管（无论归属包是否相同）抛 [IllegalArgumentException]——先到先得会
     * 静默遮蔽后来的讲述者（A2 判据 3「不静默遮蔽」）。
     *
     * @throws IllegalArgumentException [charaNo] < 0，或该角色已被接管
     */
    fun claimCharacter(charaNo: Int, packageId: String, handler: KojoRouteHandler): Registration {
        require(charaNo >= 0) { "口上路由接管的角色号必须 ≥ 0，实参=$charaNo（packageId=$packageId）" }
        val existing = charaClaims[charaNo]
        require(existing == null) {
            "角色 $charaNo 的口上路由已被 ${existing?.packageId} 接管，$packageId 的重复接管被拒" +
                "（不静默遮蔽；让位语义走 handler 的 Yield，多包共存不做隐式仲裁）"
        }
        charaClaims[charaNo] = Claim(KojoRouteKind.CHARACTER, packageId, handler)
        return object : Registration {
            override fun unregister() {
                if (charaClaims[charaNo]?.handler === handler) charaClaims.remove(charaNo)
            }
        }
    }

    /**
     * 键级接管。[key] 按大写归一取键；非 `M_KOJO` 前缀拒（口上路由面只管口上派发）；
     * 已知函数目录非空且键不在目录拒（拼错闸，与 HookApi.register 逐字同构，附最接近候选）；
     * 同键重复接管抛 [IllegalArgumentException]。
     *
     * @throws IllegalArgumentException 见上三种
     */
    fun claimFunctionKey(
        key: String,
        packageId: String,
        handler: KojoRouteHandler,
        knownKeys: Set<String>,
    ): Registration {
        val canonical = canonical(key)
        require(canonical.startsWith(KOJO_KEY_PREFIX)) {
            "口上路由只接管 M_KOJO 前缀的口上派发键，实参键=「$key」" +
                "（钩其它函数去 hooks 面；packageId=$packageId）"
        }
        val known = knownKeys.isEmpty() || canonical in knownKeys
        require(known) {
            "口上路由接管的键「$key」不在语料函数目录里" +
                "（最近候选：${nearestKey(canonical, knownKeys)}）；拼错闸与 HookApi.register 同口径（packageId=$packageId）"
        }
        val existing = keyClaims[canonical]
        require(existing == null) {
            "键 $canonical 的口上路由已被 ${existing?.packageId} 接管，$packageId 的重复接管被拒（不静默遮蔽）"
        }
        keyClaims[canonical] = Claim(KojoRouteKind.FUNCTION_KEY, packageId, handler)
        return object : Registration {
            override fun unregister() {
                if (keyClaims[canonical]?.handler === handler) keyClaims.remove(canonical)
            }
        }
    }

    /**
     * 派发解析：键级命中优先于角色级；两者皆无返回 `null`（调用侧直通）。handler 异常按
     * 让位处理并记 WARN（失败隔离，不抛给调用点——原函数与其余 hook 继续）。
     *
     * [key] 为调用点原样键（本方法内部归一）；[args] 传给 handler 的只读实参槽。
     */
    fun resolve(key: String, args: Array<ModCallArg>): KojoRouteDecision? {
        val canonical = canonical(key)
        val charaNo = charaNoOf(canonical)
        val claim = keyClaims[canonical] ?: (charaNo?.let { charaClaims[it] })
        return claim?.let { decide(it, canonical, args, charaNo) }
    }

    /** 单个接管的派发裁决：handler 异常按让位放行并记 WARN（失败隔离，§18.4 同口径）。 */
    private fun decide(claim: Claim, canonicalKey: String, args: Array<ModCallArg>, charaNo: Int?): KojoRouteDecision? =
        runCatching {
            claim.handler.onKojoDispatch(
                KojoRouteContext(
                    functionKey = canonicalKey,
                    charaNo = charaNo ?: charaNoOf(canonicalKey),
                    args = args,
                    packageId = claim.packageId,
                ),
            )
        }.fold(
            onSuccess = { decision ->
                when (decision) {
                    is KojoRouteDecision.TakeOver -> decision
                    KojoRouteDecision.Yield -> null
                }
            },
            onFailure = { t ->
                logSink(
                    "[${claim.packageId}][WARN] kojoRoute 处理器异常已按让位放行 key=$canonicalKey " +
                        "cause=${t::class.simpleName}: ${t.message}",
                )
                null
            },
        )

    /**
     * 只读投影（A2 判据 1 四级可观测的作者自查面）：角色级按角色号升序在前、键级按键字典序
     * 在后，独立快照列表。
     */
    fun routes(): List<KojoRouteRegistration> = buildList {
        charaClaims.keys.sorted().forEach { no ->
            val claim = charaClaims.getValue(no)
            add(KojoRouteRegistration(KojoRouteKind.CHARACTER, no, null, claim.packageId))
        }
        keyClaims.keys.sorted().forEach { key ->
            val claim = keyClaims.getValue(key)
            add(KojoRouteRegistration(KojoRouteKind.FUNCTION_KEY, null, key, claim.packageId))
        }
    }

    companion object {

        /** 口上派发键的统一前缀（语料锚 `KOJO_MESSAGE.ERB:17` 模板族）。 */
        const val KOJO_KEY_PREFIX = "M_KOJO"

        /** 键归一与 HookPipeline 同一单源口径（`HookPipeline.kt:479`）。 */
        private fun canonical(key: String): String = TextCase.upper(key.trim())

        /**
         * 键内最后一个 `_K<数字>` 段的角色号（数字段后随串尾或 `_`）；无 `M_KOJO` 前缀或解析
         * 不出返回 `null`。手写扫描不分配（派发热路径）。语料派发模板族的角色段恒在口上包名
         * 中缀之后（`KOJO_MESSAGE.ERB:17`），故「最后一个 `_K`」就是角色段。
         */
        fun charaNoOf(key: String): Int? {
            if (!key.startsWith(KOJO_KEY_PREFIX)) return null
            var found: Int? = null
            var searchFrom = key.length
            while (found == null && searchFrom > 0) {
                val idx = key.lastIndexOf(KCHARA_PREFIX, searchFrom - 1)
                if (idx < 0) break
                val digitsEnd = scanDigits(key, idx + KCHARA_PREFIX.length)
                val hasDigits = digitsEnd > idx + KCHARA_PREFIX.length
                if (hasDigits && (digitsEnd == key.length || key[digitsEnd] == '_')) {
                    found = key.substring(idx + KCHARA_PREFIX.length, digitsEnd).toIntOrNull()
                }
                searchFrom = idx
            }
            return found
        }

        private const val KCHARA_PREFIX = "_K"

        private fun scanDigits(s: String, from: Int): Int {
            var i = from
            while (i < s.length && s[i].isDigit()) i++
            return i
        }

        /** 拼错闸的最近候选（编辑距离 ≤ 2 内取字典序最小；无候选答「无」）。 */
        private fun nearestKey(target: String, known: Set<String>): String {
            var best: String? = null
            var bestDistance = Int.MAX_VALUE
            for (candidate in known) {
                val distance = boundedLevenshtein(target, candidate, 2)
                val closer = distance < bestDistance
                val tieBreaker = distance == bestDistance && (best == null || candidate < best)
                if (distance <= 2 && (closer || tieBreaker)) {
                    best = candidate
                    bestDistance = distance
                }
            }
            return best ?: "无（目录里没有相近键）"
        }

        /** 截断编辑距离（band = 2 即返回，防全表大键扫爆）。 */
        private fun boundedLevenshtein(a: String, b: String, band: Int): Int {
            if (kotlin.math.abs(a.length - b.length) > band) return band + 1
            val prev = IntArray(b.length + 1) { it }
            val cur = IntArray(b.length + 1)
            var capped = false
            for (i in 1..a.length) {
                cur[0] = i
                var rowMin = cur[0]
                for (j in 1..b.length) {
                    cur[j] = minOf(
                        prev[j] + 1,
                        cur[j - 1] + 1,
                        prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
                    )
                    if (cur[j] < rowMin) rowMin = cur[j]
                }
                if (rowMin > band) {
                    capped = true
                    break
                }
                cur.copyInto(prev, 0, 0, cur.size)
            }
            return if (capped) band + 1 else prev[b.length]
        }
    }
}

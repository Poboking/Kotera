package com.kotera.port.render.api

import com.kotera.port.render.frame.FragmentSnapshot
import com.kotera.port.render.frame.HitPolicy
import com.kotera.port.render.frame.LayerKind

/**
 * 一条屏声明：命中条件与它承接的片段认领。
 *
 * screenId 是包内唯一标识，仅用于声明、诊断与令牌覆写键，不参与命中裁决。
 * takeover 是根级整屏接管意图落到本元素的副本（装载器解码后逐屏盖章），缺省 null = 不声明；
 * 取值只认 [PackageScreenManifest.TAKEOVER_FULLSCREEN]，归一在 [PackageScreenManifest.parseTakeover]。
 * theme 同构：根级主题意图落到本元素的副本，缺省 null = 不声明（宿主按经典档渲染）。
 * 主题词表不在这里（属宿主壳层的身份枚举），本层只保证 wire 值合法且已归一。
 */
data class RenderDecl(
    val screenId: String,
    val match: ScreenMatch,
    val claims: List<FragmentClaimDecl>,
    val takeover: String? = null,
    val theme: String? = null,
)

/**
 * 屏命中条件。
 *
 * function 是控制台函数键，支持星号通配（整屏通配或尾部通配）；minRows 是屏最少行数；
 * shapeHash 非空表示要求结构指纹严格一致，为空表示只按函数键匹配。
 */
data class ScreenMatch(
    val function: String,
    val minRows: Int = 1,
    val shapeHash: Long? = null,
)

/**
 * 单条片段认领。
 *
 * role 是闭集语义角色，roleSuffix 只对 STEPPER 有意义（如体力、气力），
 * instance 为 -1 表示该角色全部实例；layer / priority / hitPolicy 参与跨包仲裁；
 * content 决定绘制方式：模板档由宿主内置渲染，自定义档只允许进程内 Kotlin 包。
 */
data class FragmentClaimDecl(
    val role: FragmentRole,
    val roleSuffix: String = "",
    val instance: Int = -1,
    val layer: LayerKind = LayerKind.PANEL,
    val priority: Int = 0,
    val hitPolicy: HitPolicy = HitPolicy.SWALLOW,
    val content: RenderContent = RenderContent.Template(RenderTemplate.STATUS_BAR),
)

/**
 * 绘制内容：内置模板或进程内自定义渲染体。
 *
 * 自定义档持有渲染 lambda，只在进程内存在，无法写进磁盘声明；落盘包一律用模板档。
 */
sealed interface RenderContent {
    data class Template(
        val template: RenderTemplate,
        val maxRows: Int = 8,
    ) : RenderContent

    data class Custom(
        val render: (RenderContext) -> RenderNode?,
    ) : RenderContent
}

/**
 * 内置模板闭集，wire 名即磁盘声明里的模板字段拼写。
 */
enum class RenderTemplate(val wireName: String) {
    STATUS_BAR("status_bar"),
    GAUGE_ROW("gauge_row"),
    BADGE_ROW("badge_row"),
    STEPPER_ROW("stepper_row"),
    BUTTON_ROW("button_row"),
    INFO_CARD("info_card"),
    ;

    companion object {
        /** 按 wire 名解析；未知返回 null，调用方必须 fail-closed。 */
        fun fromWire(value: String): RenderTemplate? = entries.firstOrNull { it.wireName == value }
    }
}

/**
 * 单包渲染读数快照，供作者面 status() 与设置页只读展示。
 */
data class RenderStatus(
    val packageId: String,
    val declaredScreens: Int = 0,
    val activeClaims: Int = 0,
    val delivered: Long = 0L,
    val conflicts: Int = 0,
    val failures: Int = 0,
    val timeouts: Long = 0L,
    val suspended: Boolean = false,
)

/**
 * 一个包的全部屏声明。装载期由 RT2SCREENS/1 解码得到，运行期只读。
 *
 * @param packageId 包唯一标识
 * @param screens 该包的屏声明（screenId 包内唯一）
 * @param takeover 根级整屏接管意图：缺省 null = 不声明，只认 [TAKEOVER_FULLSCREEN]（wire 值，
 *   已归一）。语义 = 本包内容铺满整视口且不透明；断言与读取方见声明面的 takeover 覆写。
 * @param theme 根级主题意图：缺省 null = 不声明（宿主壳层用经典档）；归一在 [parseTheme]。
 *   值域不在这里收口——合法 token 会原样带到宿主，由壳层查自己的身份枚举，查不到即按不声明处理。
 */
data class PackageScreenManifest(
    val packageId: String,
    val screens: List<RenderDecl>,
    val takeover: String? = null,
    val theme: String? = null,
) {

    companion object {
        /** 根级 takeover 的唯一合法值（wire 拼写，小写）。 */
        const val TAKEOVER_FULLSCREEN: String = "fullscreen"

        /** 根级 theme 的 wire 词法：小写字母/数字与 `.` `_` `-`，长度 1..32。 */
        private val THEME_TOKEN = Regex("[a-z0-9._-]{1,32}")

        /**
         * 把根级属性值归一成模型值：裁首尾空白、剥一层成对双引号、大小写不敏感。
         *
         * 未知值与空值一律返回 null（= 按不声明处理，不抛）：属性是声明方的意图，写错不该让
         * 整包拒载。
         *
         * @param raw 属性原值（可带引号，可缺省）
         * @return [TAKEOVER_FULLSCREEN] 或 null
         */
        fun parseTakeover(raw: String?): String? {
            val text = raw?.trim()?.removeSurrounding("\"")?.trim().orEmpty()
            return if (text.equals(TAKEOVER_FULLSCREEN, ignoreCase = true)) TAKEOVER_FULLSCREEN else null
        }

        /**
         * 把根级 theme 属性值归一成 wire token：裁空白、剥一层成对双引号、转小写。
         *
         * 与 [parseTakeover] 的差别：值域不在这里判（词表属宿主壳层），这里只管**词法**。
         * 词法不合（空、含空白、超长、非法字符）返回 null；词法合法但语义未知的 token **原样返回**，
         * 由宿主查身份枚举时落经典档——这样作者写错名字能被日志点名，而不是被静默吞成「没声明」。
         *
         * @param raw 属性原值（可带引号，可缺省）
         * @return 归一后的 token 或 null
         */
        fun parseTheme(raw: String?): String? {
            val text = raw?.trim()?.removeSurrounding("\"")?.trim()?.lowercase().orEmpty()
            return text.takeIf { THEME_TOKEN.matches(it) }
        }
    }
}

/**
 * 渲染上下文：自定义渲染 lambda 的唯一入口。
 *
 * 作者只能读这里给的值，不得持有宿主或 VM 引用。fragment 是本次认领的片段，
 * state 是同一拍的全屏快照，tokens 是本包生效的语义令牌，budgetMs 是软预算。
 */
data class RenderContext(
    val packageId: String,
    val screenId: String,
    val screenKey: String,
    val functionKey: String,
    val generation: Long,
    val fragment: FragmentSnapshot,
    val state: ScreenStateSnapshot,
    val tokens: RenderTokenSet,
    val language: String,
    val budgetMs: Int = 8,
)

/**
 * 屏声明结构校验器：装载期与写入前共用，返回逐条中文诊断，空列表即合法。
 */
object ScreenDeclValidator {
    const val MAX_SCREENS: Int = 32
    const val MAX_CLAIMS_PER_SCREEN: Int = 8
    const val MIN_PRIORITY: Int = 0
    const val MAX_PRIORITY: Int = 100
    const val MIN_MAX_ROWS: Int = 1
    const val MAX_MAX_ROWS: Int = 32
    const val MIN_INSTANCE: Int = -1
    const val MAX_INSTANCE: Int = 63
    const val MIN_MATCH_ROWS: Int = 1
    const val MAX_MATCH_ROWS: Int = 64

    /**
     * 预留的 HUD 节点名（W4B 裁决）：[ScreenStateSnapshot.hud] 运行期没有数据源，
     * 因此在屏声明里声明该节点一律在装载期拒载，不做静默忽略 —— 静默丢弃等于把作者
     * 的声明悄悄降级成空列表。
     */
    const val RESERVED_HUD_NODE: String = "hud"

    /** 预留 HUD 节点的统一原因句；编解码与结构校验共用同一句，避免两处措辞漂移。 */
    const val RESERVED_HUD_REASON: String = "hud 为预留字段，尚未支持"

    /** 预留 HUD 节点的完整诊断：原因 + 节点名。调用方自行补文件名与行号。 */
    fun reservedHudViolation(): String = RESERVED_HUD_REASON + "（节点 " + RESERVED_HUD_NODE + "）"

    private val packagePattern = Regex("[A-Za-z0-9._-]{1,64}")
    private val screenIdPattern = Regex("[A-Za-z0-9._-]{1,64}")
    private val functionPattern = Regex("\\*|[A-Z][A-Z0-9_]*\\*?")
    private val suffixPattern = Regex("[A-Za-z0-9._-]{0,32}")

    fun validate(manifest: PackageScreenManifest): List<String> {
        val violations = ArrayList<String>()
        if (!packagePattern.matches(manifest.packageId)) {
            violations += "包名非法：${manifest.packageId}"
        }
        if (manifest.screens.isEmpty()) {
            violations += "屏声明为空"
        }
        if (manifest.screens.size > MAX_SCREENS) {
            violations += "屏数超过 $MAX_SCREENS：${manifest.screens.size}"
        }
        val ids = HashSet<String>()
        manifest.screens.forEach { validateDecl(it, ids, violations) }
        return violations
    }

    private fun validateDecl(decl: RenderDecl, ids: MutableSet<String>, violations: MutableList<String>) {
        if (decl.screenId == RESERVED_HUD_NODE) {
            violations += reservedHudViolation()
        }
        if (!screenIdPattern.matches(decl.screenId)) {
            violations += "screenId 非法：${decl.screenId}"
        } else if (!ids.add(decl.screenId)) {
            violations += "screenId 重复：${decl.screenId}"
        }
        if (!functionPattern.matches(decl.match.function)) {
            violations += "匹配函数非法：${decl.match.function}"
        }
        if (decl.match.minRows !in MIN_MATCH_ROWS..MAX_MATCH_ROWS) {
            violations += "屏最少行数越界：${decl.match.minRows}"
        }
        if (decl.claims.isEmpty()) {
            violations += "屏 ${decl.screenId} 未声明任何片段"
        }
        if (decl.claims.size > MAX_CLAIMS_PER_SCREEN) {
            violations += "屏 ${decl.screenId} 认领数超过 $MAX_CLAIMS_PER_SCREEN"
        }
        val claimKeys = HashSet<String>()
        decl.claims.forEach { validateClaim(decl.screenId, it, claimKeys, violations) }
    }

    private fun validateClaim(
        screenId: String,
        claim: FragmentClaimDecl,
        claimKeys: MutableSet<String>,
        violations: MutableList<String>,
    ) {
        val label = "屏 $screenId 的 ${claim.role.wireName} 认领"
        if (!suffixPattern.matches(claim.roleSuffix)) {
            violations += "$label 的 roleSuffix 非法：${claim.roleSuffix}"
        } else if (claim.role != FragmentRole.STEPPER && claim.roleSuffix.isNotEmpty()) {
            violations += "$label 只有 STEPPER 允许 roleSuffix"
        }
        if (claim.instance !in MIN_INSTANCE..MAX_INSTANCE) {
            violations += "$label 的 instance 越界：${claim.instance}"
        }
        if (claim.priority !in MIN_PRIORITY..MAX_PRIORITY) {
            violations += "$label 的 priority 越界：${claim.priority}"
        }
        if (!claimKeys.add(claim.role.wireName + "|" + claim.roleSuffix + "|" + claim.instance)) {
            violations += "$label 与同屏另一条认领重复"
        }
        if (claim.content is RenderContent.Template) {
            if (claim.content.maxRows !in MIN_MAX_ROWS..MAX_MAX_ROWS) {
                violations += "$label 的 maxRows 越界：${claim.content.maxRows}"
            }
        }
    }
}

package com.eratw.port.core.mod

import com.eratw.port.core.patch.WriteGrantDeclaration
import com.eratw.port.core.vars.VarDef
import com.eratw.port.core.vars.VarType
import com.eratw.port.modapi.RuntimeScheduler

/**
 * 受控写的**作用域授权闸**（v35 / REQ-MODAPI-RW-MOTIVE REQ-2 + REQ-3）：角色量写与数组显式
 * 下标写的授权表。
 *
 * ## 为什么与 [ModDx4WriteGate] 分开
 *
 * 两者的声明面与语义都不同：全局写面按「键 = 一个变量名」授权、寻址只达 0 维标量与 1 维数组
 * 首格；本闸按「角色量键（`CFLAG:好感度` / 裸 `RELATION`）」与「数组变量名（任意显式下标）」
 * 授权，装载期还要额外判 `SAVEDATA` 与 `argCount ∈ 1..2`。塞进同一个类会让两条判据链互相
 * 污染（一个 `def` 变量要分三路判），也会把那个类的成员函数数顶过 detekt 阈值。
 *
 * ## 授权语义（fail-closed）
 *
 * - 角色量：键大写归一后**逐字匹配**；另有**裸变量名兜底**（声明 `RELATION` 即放行
 *   `RELATION:任意角色名` —— 「全体关系格」不这样声明就要逐角色写几十条）；
 * - 数组：变量名大写归一后匹配，放行该数组任意显式下标（下标由调用点给）；
 * - 其余：当场 [IllegalArgumentException]，点名 packageId 与键，**不静默吞写**。
 *
 * ## 装载期校验（坏 grant 整包拒）
 *
 * 角色 grant：键的变量部分必须存在、`isCharacterData`、非 const、非 forbid、类型与授权位一致
 * （元素下标部分留给运行期 —— 关键字是否在本局 CSV 表里只有装载完语料才知道，声明期猜不得）。
 * 数组 grant：必须存在、非角色量、`argCount ∈ 1..2`、**`SAVEDATA`**、非 const、非 forbid、
 * 类型一致。任一命中即抛，由调用方折进装载相位的整链拒绝链（与既有 `write-grants` 同口径）。
 *
 * public 而非 internal：[com.eratw.port.android.ModRuntimeAssembly] 装配相位要构造它并登记进
 * 宿主（跨模块注入缝）；判定本体（[authorizeCharacter] / [authorizeArray] / [build] 的校验链）
 * 保持 internal，只在本模块消费。
 */
class ModScopedWriteGate private constructor(
    /** packageId →（归一角色键 → 授权类型位）。含裸变量名条目（兜底匹配）。 */
    private val charGrantsByPackage: Map<String, Map<String, Boolean>>,
    /** packageId →（归一数组变量名 → 授权类型位）。 */
    private val arrayGrantsByPackage: Map<String, Map<String, Boolean>>,
    /**
     * 授权键的归一键（装载期与调用点**共用一个**）：生产 = `VariableStore.canonicalScopedKey`
     * （`CFLAG:好感度` → `CFLAG:12`），缺省 = 大写原文（台架 / 无语料）。
     *
     * 两侧只用同一个闭包，才不会出现「授权表记的是关键字、写的时候传数字」这种一格两身份。
     * 返回 null = 该键在本局解析不出来（关键字不在 CSV / 角色名表）⇒ 按未授权处理。
     */
    private val canonicalize: (String) -> String?,
) {

    /**
     * 角色量写授权（调用点闸）：候选键逐个尝试（原文键 → 数字归一键 → 各自的裸变量名），
     * 任一命中即放行，类型须与通道一致；全不命中当场抛 [IllegalArgumentException]。
     *
     * 为什么要多个候选：授权键是**文本**，而 `CFLAG:好感度` 与 `CFLAG:12` 是同一格。
     * 只按原文匹配会让作者「声明了关键字、写的时候用了数字」被拒 —— 那不是安全，
     * 是把同一个格拆成两种身份。候选由调用点在解析出下标后补齐
     * （[com.eratw.port.core.mod.StoreCharacterWriteApi]）。
     */
    internal fun authorizeCharacter(packageId: String, keys: List<String>, wantStr: Boolean) {
        val table = charGrantsByPackage[packageId].orEmpty()
        val granted = keys.firstNotNullOfOrNull { key ->
            canonicalize(key)?.let { canonical -> table[canonical] ?: table[canonical.substringBefore(':')] }
        }
        if (granted == null) {
            throw IllegalArgumentException(
                "角色变量写未授权：$packageId/${keys.firstOrNull().orEmpty()}（manifest 的 " +
                    "character-write-grants 未声明该键（或该裸变量名）；未声明的键不可写 —— " +
                    "fail-closed，不静默吞写）",
            )
        }
        if (granted != wantStr) {
            throw IllegalArgumentException(
                "角色变量写类型不符：$packageId/${keys.firstOrNull().orEmpty()}（character-write-grants " +
                    "声明为 ${if (granted) "STR" else "INT"}，本入口是 " +
                    "${if (wantStr) "STR" else "INT"} 通道；不隐式转换）",
            )
        }
    }

    /**
     * 数组显式下标写授权（调用点闸）：变量名命中即放行（下标由调用点给），类型须一致；
     * 其余当场抛 [IllegalArgumentException]。
     */
    internal fun authorizeArray(packageId: String, name: String, wantStr: Boolean) {
        val granted = arrayGrantsByPackage[packageId]?.get(canonicalize(name) ?: canonicalKey(name))
        if (granted == null) {
            throw IllegalArgumentException(
                "数组元素写未授权：$packageId/$name（manifest 的 array-write-grants 未声明该变量；" +
                    "未声明的键不可写 —— fail-closed，不静默吞写）",
            )
        }
        if (granted != wantStr) {
            throw IllegalArgumentException(
                "数组写类型不符：$packageId/$name（array-write-grants 声明为 " +
                    "${if (granted) "STR" else "INT"}，本入口是 ${if (wantStr) "STR" else "INT"} 通道；不隐式转换）",
            )
        }
    }

    /** 键的大写归一（与变量层寻址、全局写面同口径：trim + 大写，IGNORE CASE）。 */
    private fun canonicalKey(key: String): String = key.trim().uppercase(java.util.Locale.ROOT)

    companion object {

        /**
         * 装配相位构造点（生产唯一入口）：两张授权表 → 校验后的闸。
         *
         * [characterGrantsByPackage] / [arrayGrantsByPackage] = packageId → 该包 manifest 对应段
         * 原文（解码产物）；[defOf] = 键 → 引擎变量定义（生产 = `VariableStore.registry::def`，
         * 大小写不敏感），校验的存在性 / 形态权威。校验失败抛 [IllegalArgumentException]，
         * 消息逐条点名 packageId 与键、期望 vs 实际。
         */
        fun build(
            characterGrantsByPackage: Map<String, List<WriteGrantDeclaration>>,
            arrayGrantsByPackage: Map<String, List<WriteGrantDeclaration>>,
            defOf: (String) -> VarDef?,
            canonicalize: (String) -> String? = { it.trim().uppercase(java.util.Locale.ROOT) },
        ): ModScopedWriteGate = ModScopedWriteGate(
            charGrantsByPackage = validate(characterGrantsByPackage, defOf, canonicalize) { packageId, grant, def ->
                characterGrantRejections(packageId, grant, def)
            },
            arrayGrantsByPackage = validate(arrayGrantsByPackage, defOf, canonicalize) { packageId, grant, def ->
                arrayGrantRejections(packageId, grant, def)
            },
            canonicalize = canonicalize,
        )

        /** 逐包逐条校验，坏 grant 当场抛（首个原因即终局，不攒批、不降级）。 */
        private fun validate(
            grantsByPackage: Map<String, List<WriteGrantDeclaration>>,
            defOf: (String) -> VarDef?,
            canonicalize: (String) -> String?,
            rejections: (String, WriteGrantDeclaration, VarDef?) -> String?,
        ): Map<String, Map<String, Boolean>> {
            val out = LinkedHashMap<String, Map<String, Boolean>>()
            for ((packageId, grants) in grantsByPackage) {
                if (grants.isEmpty()) continue
                val table = LinkedHashMap<String, Boolean>()
                for (grant in grants) {
                    // 角色键的变量部分 = 第一个冒号之前；数组键就是整名（不含冒号）。
                    val reason = rejections(packageId, grant, defOf(grant.name.substringBefore(':')))
                    if (reason != null) throw IllegalArgumentException(reason)
                    // 归一键解析失败 ⇒ 坏 grant（关键字不在本局 CSV / 角色名表里）：装载期拒，
                    // 不留到运行期变成「我声明了却写不进去」。
                    val canonical = canonicalize(grant.name) ?: throw IllegalArgumentException(
                        "${grant.name} 的关键字在本局解析不出来（CSV 名字表 / 角色名表没有它）；" +
                            "坏 grant 装载期整链拒",
                    )
                    table[canonical] = grant.isStr
                }
                out[packageId] = table
            }
            return out
        }

        /**
         * 角色 grant 的判据链（首个非 null 即拒绝原因；全部放行返回 null）。
         *
         * **不校验元素下标**：关键字是否在本局 CSV / 角色名表里只有装载完语料才知道，声明期
         * 猜不得 —— 下标解析失败在运行期由 `CharacterKeyAddress` 以 IAE 点名（fail-fast 到作者）。
         */
        private fun characterGrantRejections(
            packageId: String,
            grant: WriteGrantDeclaration,
            def: VarDef?,
        ): String? {
            val key = grant.name
            if (def == null) {
                return "character-write-grants 键不存在：$packageId/$key" +
                    "（引擎变量表里没有变量「${key.substringBefore(':')}」；坏 grant 装载期整链拒）"
            }
            return when {
                !def.isCharacterData -> "character-write-grants 键不是角色变量：$packageId/$key" +
                    "（全局量写走 write-grants + gameState.setIntVar；坏 grant 装载期整链拒）"
                def.isConst -> "character-write-grants 键是常量：$packageId/$key" +
                    "（CSV/GAMEBASE 常量与 #DIM CONST 不可写；坏 grant 装载期整链拒）"
                def.isForbid -> "character-write-grants 键尺寸为 0：$packageId/$key" +
                    "（IsForbid 变量不可使用；坏 grant 装载期整链拒）"
                def.type == VarType.FLOAT -> "character-write-grants 键类型不符：$packageId/$key" +
                    "（引擎定义是 FLOAT，本写面只有 INT 通道；坏 grant 装载期整链拒）"
                (def.type == VarType.STR) != grant.isStr -> "character-write-grants 键类型不符：" +
                    "$packageId/$key（引擎定义是 ${def.type}，授权写的是 " +
                    "${if (grant.isStr) "STR" else "INT"}；本版只开 INT，不隐式转换，坏 grant 装载期整链拒）"
                else -> null
            }
        }

        /** 数组 grant 的判据链（同 [characterGrantRejections] 的单一出口形）。 */
        private fun arrayGrantRejections(
            packageId: String,
            grant: WriteGrantDeclaration,
            def: VarDef?,
        ): String? {
            val key = grant.name
            if (def == null) {
                return "array-write-grants 键不存在：$packageId/$key（引擎变量表里没有这个名字；坏 grant 装载期整链拒）"
            }
            return when {
                def.isCharacterData -> "array-write-grants 键是角色变量：$packageId/$key" +
                    "（角色量写走 character-write-grants + characterWrite.setInt；坏 grant 装载期整链拒）"
                def.argCount !in 1..2 -> "array-write-grants 键不可按显式下标寻址：$packageId/$key" +
                    "（${def.argCount} 个下标的变量，本写面只达 1 维 / 2 维；坏 grant 装载期整链拒）"
                !def.isSavedata -> "array-write-grants 键不是 SAVEDATA：$packageId/$key" +
                    "（非 SAVEDATA 数组每次读档重建，写进去下一帧就没了；坏 grant 装载期整链拒）"
                def.isConst -> "array-write-grants 键是常量：$packageId/$key" +
                    "（CSV/GAMEBASE 常量与 #DIM CONST 不可写；坏 grant 装载期整链拒）"
                def.isForbid -> "array-write-grants 键尺寸为 0：$packageId/$key" +
                    "（IsForbid 变量不可使用；坏 grant 装载期整链拒）"
                def.type == VarType.FLOAT -> "array-write-grants 键类型不符：$packageId/$key" +
                    "（引擎定义是 FLOAT，本写面只有 INT 通道；坏 grant 装载期整链拒）"
                (def.type == VarType.STR) != grant.isStr -> "array-write-grants 键类型不符：" +
                    "$packageId/$key（引擎定义是 ${def.type}，授权写的是 " +
                    "${if (grant.isStr) "STR" else "INT"}；本版只开 INT，不隐式转换，坏 grant 装载期整链拒）"
                else -> null
            }
        }
    }
}

/**
 * 一个 mod 包的**作用域写** facade（[com.eratw.port.modapi.CharacterWriteApi] /
 * [com.eratw.port.modapi.ArrayWriteApi] 的生产供给）。
 *
 * 语义链与全局写面逐字同构：① 授权闸在**调用点当场判**（fail-fast，异常栈指到作者代码）；
 * ② 通过后经该 context 的 [RuntimeScheduler.submit] 排队到转移边界，落库体在 VM 线程执行。
 */
internal class ModScopedWrite(
    private val packageId: String,
    private val gate: ModScopedWriteGate,
    private val scheduler: RuntimeScheduler,
    private val applyIntAt: (String, LongArray, Long) -> Unit,
) {

    /**
     * 角色量写：[grantKeys] 是授权匹配的候选键（原文键 + 数字归一键，见
     * [ModScopedWriteGate.authorizeCharacter]），[name] + [indices] 是落库寻址
     * （`indices[0]` = charIndex）。两者分开传的理由：授权粒度是「作者声明的那个键」，
     * 落库粒度是「变量名 + 完整下标」，把键拆开再拼回去只会多一次出错机会。
     */
    fun enqueueCharacterInt(grantKeys: List<String>, name: String, indices: LongArray, value: Long) {
        gate.authorizeCharacter(packageId, grantKeys, wantStr = false)
        scheduler.submit { applyIntAt(name, indices, value) }
    }

    /** 数组元素写：[name] 即变量名，[indices] 是显式下标（个数须与声明一致，落库时由引擎判）。 */
    fun enqueueArrayInt(name: String, indices: LongArray, value: Long) {
        gate.authorizeArray(packageId, name, wantStr = false)
        scheduler.submit { applyIntAt(name, indices, value) }
    }

    /** 供 `canWrite` 用的纯查询（不排队、不改状态）：角色量。 */
    fun grantCharacter(grantKeys: List<String>) = gate.authorizeCharacter(packageId, grantKeys, wantStr = false)

    /** 供 `canWrite` 用的纯查询：数组。 */
    fun grantArray(name: String) = gate.authorizeArray(packageId, name, wantStr = false)
}

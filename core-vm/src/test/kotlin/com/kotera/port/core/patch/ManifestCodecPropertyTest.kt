package com.kotera.port.core.patch

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.vars.DimSpec
import java.util.SplittableRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ManifestCodec 属性测试（TRIPLE 波次 P2/P3 第一块砖）。
 *
 * 为什么不是又一批样例：18 段线格式的字段组合是笛卡尔积，样例永远列不完。
 * 这里用固定种子的随机描述符，把四条不变量钉成可执行谓词：
 *   ① 字节往返幂等：encode(decode(encode(d))) 与 encode(d) 逐字节相同；
 *   ② 确定性：同一描述符两次 encode 逐字节相同；
 *   ③ 语义保真：包身份 / 版本 / 维度表在往返后不漂移；
 *   ④ 破坏输入只许格式异常：截断或删行后要么抛 [ManifestFormatException]，
 *      要么返回一个仍可再编码的自洽模型 —— 绝不允许半成品。
 *
 * ④ 是这批最有价值的一条：它把「解码器绝不返回半成品」从 KDoc 承诺变成机器判据。
 * 负控同时统计拒载次数，保证「不是所有破坏样本都恰好合法绕过」。
 * 种子固定 ⇒ 失败可复现；新 seed 只扩不改，失败信息带轮次。
 */
class ManifestCodecPropertyTest {

    // -------------------------------------------------------------------
    // 四条不变量
    // -------------------------------------------------------------------

    @Test
    fun roundTripBytesAreIdempotent() {
        val r = SplittableRandom(0x5EED_2026L)
        repeat(400) { i ->
            val d = randomDescriptor(r)
            val once = ManifestCodec.encode(d)
            val back = ManifestCodec.decode(once)
            val twice = ManifestCodec.encode(back)
            assertContentEquals(once, twice, "第 $i 轮字节往返不幂等（包 ${d.packageId}）")
        }
    }

    @Test
    fun encodeIsDeterministic() {
        val r = SplittableRandom(0x0DE7_2026L)
        repeat(300) { i ->
            val d = randomDescriptor(r)
            val a = ManifestCodec.encode(d)
            val b = ManifestCodec.encode(d)
            assertContentEquals(a, b, "第 $i 轮两次 encode 不一致（包 ${d.packageId}）")
        }
    }

    @Test
    fun semanticFieldsSurviveRoundTrip() {
        val r = SplittableRandom(0x5E4A_2026L)
        repeat(300) { i ->
            val d = randomDescriptor(r)
            val back = ManifestCodec.decode(ManifestCodec.encode(d))
            assertEquals(d.packageId, back.packageId, "第 $i 轮 packageId 漂移")
            assertEquals(d.version, back.version, "第 $i 轮 version 漂移")
            assertEquals(d.globalDims.size, back.globalDims.size, "第 $i 轮 globalDims 数量漂移")
            for (k in d.globalDims.indices) {
                assertEquals(d.globalDims[k].name, back.globalDims[k].name, "第 $i 轮 dim 名漂移")
                assertEquals(d.globalDims[k].dims.toList(), back.globalDims[k].dims.toList(), "第 $i 轮 dim 形状漂移")
            }
            assertEquals(d.displayName, back.displayName, "第 $i 轮 displayName 漂移")
            assertEquals(d.jobDeclarations.size, back.jobDeclarations.size, "第 $i 轮 job 声明数量漂移")
        }
    }

    @Test
    fun truncationNeverYieldsHalfModel() {
        val r = SplittableRandom(0x7B0C_2026L)
        var rejected = 0
        repeat(300) { i ->
            val bytes = ManifestCodec.encode(randomDescriptor(r))
            val cut = r.nextInt(1, bytes.size)
            val head = bytes.copyOf(cut)
            try {
                val back = ManifestCodec.decode(head)
                // 极少见：截断恰好落在合法边界。此时必须仍可再编码并再解回同一身份。
                val twice = ManifestCodec.encode(back)
                assertEquals(back.packageId, ManifestCodec.decode(twice).packageId, "第 $i 轮截断档再编码后身份漂移")
            } catch (e: ManifestFormatException) {
                // 期望路径：拒载。消息必须可定位，计数保证负控没有退化成「全部合法绕过」。
                assertTrue(!e.message.isNullOrBlank(), "第 $i 轮拒载消息为空")
                rejected++
            } catch (e: Exception) {
                throw AssertionError(
                    "第 $i 轮截断到 $cut/${bytes.size} 字节抛了非格式异常 ${e::class.simpleName}: ${e.message}", e,
                )
            }
        }
        assertTrue(rejected > 0, "300 个截断样本全部被当作合法档，负控失效")
    }

    @Test
    fun deletedLineNeverYieldsHalfModel() {
        val r = SplittableRandom(0x11AE_2026L)
        var rejected = 0
        repeat(300) { i ->
            val lines = String(ManifestCodec.encode(randomDescriptor(r)), Charsets.UTF_8)
                .split("\n").dropLast(1).toMutableList()
            if (lines.size <= 2) return@repeat
            lines.removeAt(r.nextInt(1, lines.size))
            val bytes = (lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
            try {
                val back = ManifestCodec.decode(bytes)
                val twice = ManifestCodec.encode(back)
                assertEquals(back.packageId, ManifestCodec.decode(twice).packageId, "第 $i 轮删行档再编码后身份漂移")
            } catch (e: ManifestFormatException) {
                // 拒载且消息必须可定位：空消息 = 诊断退化，同样算违反不变量。
                assertTrue(!e.message.isNullOrBlank(), "第 $i 轮拒载消息为空")
                rejected++
            } catch (e: Exception) {
                throw AssertionError(
                    "第 $i 轮删行后抛了非格式异常 ${e::class.simpleName}: ${e.message}", e,
                )
            }
        }
        assertTrue(rejected > 0, "300 个删行样本全部被当作合法档，负控失效")
    }

    @Test
    fun corruptByteNeverCrashesWithUnrelatedException() {
        val r = SplittableRandom(0xC0FF_EE26L)
        var rejected = 0
        repeat(400) { i ->
            val bytes = ManifestCodec.encode(randomDescriptor(r))
            val pos = r.nextInt(0, bytes.size)
            val mutated = bytes.copyOf()
            mutated[pos] = (mutated[pos].toInt() xor (1 shl r.nextInt(8))).toByte()
            try {
                val back = ManifestCodec.decode(mutated)
                val twice = ManifestCodec.encode(back)
                assertTrue(
                    ManifestCodec.decode(twice).packageId == back.packageId,
                    "第 $i 轮篡改字节 $pos 后解码成功但再编码不保真",
                )
            } catch (e: ManifestFormatException) {
                // 拒载且消息必须可定位：空消息 = 诊断退化，同样算违反不变量。
                assertTrue(!e.message.isNullOrBlank(), "第 $i 轮拒载消息为空")
                rejected++
            } catch (e: Exception) {
                throw AssertionError(
                    "第 $i 轮篡改字节 $pos 抛了非格式异常 ${e::class.simpleName}: ${e.message}", e,
                )
            }
        }
        assertTrue(rejected > 0, "400 个篡改样本全部被当作合法档，负控失效")
    }

    // -------------------------------------------------------------------
    // 随机描述符：字段取合法域内的随机值，形态只走 /3 与 /4（18 段基础形）
    // 拆成 base / declarations / 各域小函数，既压住方法长度，也让每段约束就近可见。
    // -------------------------------------------------------------------

    private fun randomDescriptor(r: SplittableRandom): ModuleDescriptor =
        randomDeclarations(randomBase(r), r)

    private fun randomBase(r: SplittableRandom): ModuleDescriptor = ModuleDescriptor(
        packageId = "mod." + token(r, 1, 8),
        version = "${r.nextInt(10)}.${r.nextInt(10)}.${r.nextInt(10)}",
        requires = List(r.nextInt(0, 4)) { "mod." + token(r, 1, 6) }.distinct(),
        loadAfter = List(r.nextInt(0, 3)) { "mod." + token(r, 1, 6) }.distinct(),
        externalCalls = List(r.nextInt(0, 4)) { token(r, 1, 8).uppercase() }.distinct(),
        overrideFunctions = List(r.nextInt(0, 3)) { token(r, 1, 8).uppercase() }.toSet(),
        exportedMacros = List(r.nextInt(0, 3)) { token(r, 1, 6).uppercase() to str(r, 8) }.toMap(),
        artifactSha256 = if (r.nextBoolean()) hex(r, 64) else "",
        globalDims = List(r.nextInt(0, 5)) { randomDim(r) }.distinctBy { it.name },
        privateDims = randomPrivateDims(r),
        csvPatches = randomCsvPatches(r),
        csvValuePatches = randomCsvValuePatches(r),
        entityRefs = List(r.nextInt(0, 3)) { token(r, 1, 8).uppercase() }.toSet(),
    )

    private fun randomDeclarations(base: ModuleDescriptor, r: SplittableRandom): ModuleDescriptor =
        base.copy(
            componentSchemas = List(r.nextInt(0, 3)) { randomSchema(r) }.distinctBy { it.name },
            entityArchetypes = List(r.nextInt(0, 3)) {
                EntityArchetype(token(r, 1, 6), List(r.nextInt(0, 3)) { token(r, 1, 6) }.distinct())
            }.distinctBy { it.name },
            relationshipSchemas = List(r.nextInt(0, 3)) { randomRelationship(r) }.distinctBy { it.name },
            hookDeclarations = List(r.nextInt(0, 3)) {
                HookDeclaration(
                    "F_" + token(r, 1, 6).uppercase(),
                    HookPhase.entries.toList()[r.nextInt(HookPhase.entries.size)],
                    priority = r.nextInt(0, 5),
                    mayMutateArgs = r.nextBoolean(),
                )
            }.distinctBy { it.targetKey },
            interactionHookDeclarations = List(r.nextInt(0, 3)) {
                InteractionHookDeclaration(
                    InteractionPhase.entries.toList()[r.nextInt(InteractionPhase.entries.size)],
                    priority = r.nextInt(0, 5),
                )
            },
            phaseDeclarations = List(r.nextInt(0, 3)) {
                PhaseDeclaration("P_" + token(r, 1, 6).uppercase(), priority = r.nextInt(0, 5))
            }.distinctBy { it.name },
            jobDeclarations = List(r.nextInt(0, 3)) {
                JobDeclaration(
                    "J_" + token(r, 1, 6).uppercase(),
                    "DAY_START",
                    firstDay = r.nextLong(0, 30),
                    everyDays = if (r.nextBoolean()) r.nextLong(1, 10) else null,
                    priority = r.nextInt(0, 5),
                )
            }.distinctBy { it.jobId },
            jobTemplateDeclarations = List(r.nextInt(0, 3)) {
                // REPLAY 与 maxCatchUp 是构造期耦合不变量（ExtensionDeclarations.kt:134）。
                val replay = r.nextBoolean()
                JobTemplateDeclaration(
                    "T_" + token(r, 1, 6).uppercase(),
                    "DAY_END",
                    priority = r.nextInt(0, 5),
                    catchUp = if (replay) JobCatchUp.REPLAY else JobCatchUp.MISS_ONCE,
                    maxCatchUp = if (replay) r.nextLong(1, 5) else null,
                )
            }.distinctBy { it.templateKey },
            displayName = if (r.nextInt(4) == 0) str(r, 10) else "",
            author = if (r.nextInt(4) == 0) str(r, 10) else "",
            description = if (r.nextInt(4) == 0) str(r, 20) else "",
        )

    private fun randomPrivateDims(r: SplittableRandom): Map<String, List<DimSpec>> =
        List(r.nextInt(0, 3)) {
            "@F" + token(r, 1, 5) to List(r.nextInt(1, 4)) { randomDim(r) }.distinctBy { it.name }
        }.toMap()

    private fun randomCsvPatches(r: SplittableRandom): List<CsvKeywordPatch> =
        List(r.nextInt(0, 3)) {
            CsvKeywordPatch(csvTable(r), r.nextInt(-1, 20), token(r, 1, 8), isAlias = r.nextInt(4) == 0)
        }.distinctBy { it.tableName to it.keyword }

    private fun randomCsvValuePatches(r: SplittableRandom): List<CsvValuePatch> =
        List(r.nextInt(0, 3)) {
            // op 与 value 是构造期耦合不变量（ModuleDescriptor.kt:90）：
            // REMOVE 必须无值，ADD/REPLACE 必须有值。生成器自己守住。
            val op = CsvPatchOp.entries.toList()[r.nextInt(CsvPatchOp.entries.size)]
            CsvValuePatch(
                csvTable(r),
                "NO:" + r.nextInt(0, 20),
                token(r, 1, 8),
                op,
                if (op == CsvPatchOp.REMOVE) null else str(r, 8).ifEmpty { "v" },
            )
        }

    private fun randomDim(r: SplittableRandom): DimSpec {
        val isStr = r.nextInt(4) == 0
        val isFloat = !isStr && r.nextInt(5) == 0
        val isConst = r.nextInt(6) == 0
        return DimSpec(
            name = "V" + token(r, 1, 6),
            isStr = isStr,
            dims = IntArray(r.nextInt(1, 4)) { r.nextInt(0, 5) },
            isConst = isConst,
            isRef = r.nextInt(8) == 0,
            isGlobal = r.nextBoolean(),
            isSavedata = r.nextInt(3) == 0,
            isCharaData = r.nextInt(4) == 0,
            isStatic = r.nextBoolean(),
            isPrivate = r.nextInt(5) == 0,
            // 常量维度必须带默认值，否则构造期不变量会先于编解码失败（那是生成器的问题，不是产品的）。
            defaultsInt = if (isConst || r.nextInt(4) == 0) {
                LongArray(r.nextInt(0, 3)) { r.nextLong(-100, 100) }
            } else {
                null
            },
            defaultsStr = if (isStr && r.nextInt(3) == 0) List(r.nextInt(0, 3)) { str(r, 6) } else null,
            defaultsFloat = if (isFloat && r.nextInt(3) == 0) r.nextDouble(-10.0, 10.0) else null,
            isFloat = isFloat,
        )
    }

    private fun randomSchema(r: SplittableRandom): ComponentSchema {
        val fields = List(r.nextInt(0, 3)) {
            // entity-ref 只对整型字段合法（EntityContracts.kt:55），生成器自己守住。
            val type = if (r.nextBoolean()) ComponentFieldType.INT else ComponentFieldType.STR
            ComponentFieldSpec(
                token(r, 1, 6),
                type,
                isEntityRef = type == ComponentFieldType.INT && r.nextInt(4) == 0,
            )
        }.distinctBy { it.name.uppercase() }
        return ComponentSchema("mod." + token(r, 1, 6), "C" + token(r, 1, 6), fields)
    }

    private fun randomRelationship(r: SplittableRandom): RelationshipSchema {
        val name = "R_" + token(r, 1, 6).uppercase()
        val autoInverse = r.nextInt(3) == 0
        return RelationshipSchema(
            name,
            directed = if (autoInverse) true else r.nextBoolean(),
            dedupeEdges = r.nextBoolean(),
            cascadeOnDestroy = r.nextBoolean(),
            autoInverse = autoInverse,
            // 自动反向关系必须带非空且不等于自身的 inverseName（EntityContracts.kt:133-136）。
            inverseName = if (autoInverse) name + "_INV" else null,
        )
    }

    // -------------------------------------------------------------------
    // 随机原料：只用合法字符域，避免生成器自己制造非法输入
    // -------------------------------------------------------------------

    private fun token(r: SplittableRandom, minLen: Int, maxLen: Int): String {
        val letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val body = letters + "0123456789_"
        val n = r.nextInt(minLen, maxLen + 1)
        return buildString(n) {
            append(letters[r.nextInt(letters.length)])
            repeat(n - 1) { append(body[r.nextInt(body.length)]) }
        }
    }

    /** 含中文、空格、竖线、制表与换行：这些正是 hex 编码层最容易被「顺手 trim」破坏的值。 */
    private fun str(r: SplittableRandom, maxLen: Int): String {
        val pool = "abcXYZ019 _-|:\t\n中文測試あアéü"
        val n = r.nextInt(0, maxLen + 1)
        return buildString(n) { repeat(n) { append(pool[r.nextInt(pool.length)]) } }
    }

    private fun hex(r: SplittableRandom, len: Int): String {
        val digits = "0123456789abcdef"
        return buildString(len) { repeat(len) { append(digits[r.nextInt(16)]) } }
    }

    private fun csvTable(r: SplittableRandom): String =
        listOf("CFLAG", "TALENT", "EXP")[r.nextInt(3)]
}

package com.eratw.port.core.lineage.genetics

import com.eratw.port.core.mech.MechanicRng
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.io.File

/**
 * L2.1 genetics 判据测试（CONTRACT-HIMERA-W3.md §2-L2.1 判据①-④）。
 *
 * 判据映射：
 * - ① [判据①_同seed双进程fork第二个JVM逐字段相同]：真 fork 第二个 JVM 跑同一合成并逐字段比对；
 *   另由 [判据①_同seed同输入进程内重复合成逐字段相同] 钉进程内确定性。
 * - ② [判据②_d零半一母系权重与母系特征命中率单调不减]：逐种子连续性状单调 + 母系部件/掩码命中率单调。
 * - ③ [判据③_部件集只能来自白名单_越界即构造失败]：未知部件名、越界掩码位、越界数值均 fail-closed。
 * - ④ [判据④_本包主源码静态扫描无JDK随机类与Kotlin随机包]：读主源码文件文本断言。
 */
class GeneticsSynthesizerTest {

    private val seedSource: GeneticsSeedSource = GeneticsSeedSource { seed -> LcgMechanicRng(seed) }
    private val synthesizer: GeneticsSynthesizer = GeneticsSynthesizer(seedSource)

    // ---- 判据①：确定性 ----

    @Test
    fun `判据① 同seed同输入进程内重复合成逐字段相同`() {
        val mother = motherSummary()
        val father = fatherSummary()
        val first = synthesizer.synthesize(SEED, mother, father, BLOOD_HALF)
        val second = synthesizer.synthesize(SEED, mother, father, BLOOD_HALF)
        assertEquals(first, second)
    }

    @Test
    fun `判据① 同seed双进程fork第二个JVM逐字段相同`() {
        val mother = motherSummary()
        val father = fatherSummary()
        val expected = synthesizer.synthesize(SEED, mother, father, BLOOD_HALF)

        val childOutput = runForkedChild(SEED, mother, father, BLOOD_HALF)
        val actual = parseChildDescriptor(childOutput)

        // 子进程必须真的跑过并打印就绪标记；起不来时 runForkedChild 已断言 exit=0，不许 skip。
        assertTrue(childOutput.contains(CHILD_READY_MARKER), "子进程缺少就绪标记，输出：\n$childOutput")
        assertEquals(expected, actual, "fork 子进程与本进程合成结果必须逐字段一致")
    }

    // ---- 判据②：血统浓度单调性 ----

    @Test
    fun `判据② d=0_0_5_1 连续性状与母系特征命中率单调不减`() {
        val mother = motherSummary()
        val father = fatherSummary()
        val dValues = listOf(BLOOD_ZERO, BLOOD_HALF, BLOOD_ONE)
        val motherOnlyParts = mother.raceParts - father.raceParts
        val motherOnlyMaskBits = listOf(SensitivityMask.SKIN, SensitivityMask.EAR, SensitivityMask.NECK)

        val satSum = LongArray(dValues.size)
        val lightSum = LongArray(dValues.size)
        val bustSum = LongArray(dValues.size)
        val partHit = IntArray(dValues.size)
        val maskHit = IntArray(dValues.size)
        var perSeedViolations = 0

        for (seed in 1..MONOTONIC_SEED_COUNT) {
            val at = dValues.map { d -> synthesizer.synthesize(seed.toLong(), mother, father, d) }
            val d0 = at[INDEX_ZERO]
            val dHalf = at[INDEX_ONE]
            val d1 = at[INDEX_TWO]

            // 同 seed 下抖动序列跨 d 相同，母值大于父值时连续性状必须逐种子单调不减。
            if (d0.hairSat > dHalf.hairSat || dHalf.hairSat > d1.hairSat) perSeedViolations++
            if (d0.hairLight > dHalf.hairLight || dHalf.hairLight > d1.hairLight) perSeedViolations++
            if (d0.bustPotential > dHalf.bustPotential || dHalf.bustPotential > d1.bustPotential) perSeedViolations++

            for ((index, descriptor) in at.withIndex()) {
                satSum[index] += descriptor.hairSat.toLong()
                lightSum[index] += descriptor.hairLight.toLong()
                bustSum[index] += descriptor.bustPotential.toLong()
                partHit[index] += motherOnlyParts.count { it in descriptor.raceParts }
                maskHit[index] += motherOnlyMaskBits.count { (descriptor.sensitivityMask and it) != 0 }
            }
        }

        assertEquals(0, perSeedViolations, "存在逐种子单调性违例（连续性状随 d 下降）")

        // 统计口径一：连续性状样本均值随 d 单调不减（整数和比较，避免浮点容差）。
        for (index in INDEX_ZERO until INDEX_TWO) {
            assertTrue(satSum[index] <= satSum[index + 1], "hairSat 均值未随 d 单调：${satSum.toList()}")
            assertTrue(lightSum[index] <= lightSum[index + 1], "hairLight 均值未随 d 单调：${lightSum.toList()}")
            assertTrue(bustSum[index] <= bustSum[index + 1], "bustPotential 均值未随 d 单调：${bustSum.toList()}")
        }

        // 统计口径二：母系独有部件 / 敏感度位命中率随 d 单调不减。
        val partRate = partHit.map { it.toDouble() / (MONOTONIC_SEED_COUNT * motherOnlyParts.size) }
        val maskRate = maskHit.map { it.toDouble() / (MONOTONIC_SEED_COUNT * motherOnlyMaskBits.size) }
        for (index in INDEX_ZERO until INDEX_TWO) {
            assertTrue(partRate[index] <= partRate[index + 1] + RATE_EPSILON, "母系部件命中率未单调：$partRate")
            assertTrue(maskRate[index] <= maskRate[index + 1] + RATE_EPSILON, "母系掩码命中率未单调：$maskRate")
        }

        // 端点精确：d=0 母系独有特征零命中；d=1 母系独有特征全命中。
        assertEquals(0, partHit[INDEX_ZERO], "d=0 不应继承母系独有部件")
        assertEquals(MONOTONIC_SEED_COUNT * motherOnlyParts.size, partHit[INDEX_TWO], "d=1 应全继承母系独有部件")
        assertEquals(0, maskHit[INDEX_ZERO], "d=0 不应置位母系独有敏感度位")
        assertEquals(MONOTONIC_SEED_COUNT * motherOnlyMaskBits.size, maskHit[INDEX_TWO], "d=1 应全置位母系独有敏感度位")
    }

    // ---- 判据③：白名单 fail-closed ----

    @Test
    fun `判据③ 部件集只能来自白名单 未知名字与越界字段构造失败`() {
        val parsed = RaceParts.fromNames(listOf("ears", "TAIL", "  horns "))
        assertEquals(setOf(Part.EARS, Part.TAIL, Part.HORNS), parsed)
        assertEquals(RaceParts.WHITELIST, Part.entries.toSet())

        assertFailsWith<IllegalArgumentException> { RaceParts.fromNames(listOf("EARS", "NO_SUCH_PART")) }
        assertFailsWith<IllegalArgumentException> { RaceParts.fromNames(listOf("  ")) }
        // 白名单自身与合法枚举集合必须通过校验。
        RaceParts.requireWhitelist(RaceParts.WHITELIST)
        RaceParts.requireWhitelist(setOf(Part.EARS, Part.TAIL))

        // 越界掩码位（bit7 未定义）构造失败。
        assertFailsWith<IllegalArgumentException> {
            AppearanceDescriptor(
                hairHue = 0, hairSat = 0, hairLight = 0, eyeHue = 0, bustPotential = 0,
                raceParts = setOf(Part.EARS), sensitivityMask = UNKNOWN_MASK_BIT,
            )
        }
        // 色相越界。
        assertFailsWith<IllegalArgumentException> {
            AppearanceDescriptor(
                hairHue = HUE_OVER_MAX, hairSat = 0, hairLight = 0, eyeHue = 0, bustPotential = 0,
                raceParts = emptySet(), sensitivityMask = 0,
            )
        }
        // 双亲摘要百分位越界。
        assertFailsWith<IllegalArgumentException> {
            ParentSummary(
                hairHue = 0, hairSat = PERCENT_OVER_MAX, hairLight = 0, eyeHue = 0, bustPotential = 0,
                raceParts = emptySet(), sensitivityMask = 0,
            )
        }
    }

    // ---- 判据④：静态扫描 ----

    @Test
    fun `判据④ 本包主源码静态扫描无JDK随机类与Kotlin随机包`() {
        val sourceDir = locateGeneticsSourceDir()
        val ktFiles = sourceDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(ktFiles.isNotEmpty(), "未找到 genetics 主源码目录：${sourceDir.absolutePath}")
        for (file in ktFiles) {
            val text = file.readText(Charsets.UTF_8)
            assertFalse(text.contains(FORBIDDEN_JDK_RANDOM), "${file.name} 出现禁用的 JDK 随机类引用")
            assertFalse(text.contains(FORBIDDEN_KOTLIN_RANDOM), "${file.name} 出现禁用的 Kotlin 随机包引用")
        }
    }

    // ---- 补充：边界与端点语义 ----

    @Test
    fun `血统浓度越界与NaN一律fail-closed`() {
        val mother = motherSummary()
        val father = fatherSummary()
        assertFailsWith<IllegalArgumentException> { synthesizer.synthesize(SEED, mother, father, BLOOD_NEGATIVE) }
        assertFailsWith<IllegalArgumentException> { synthesizer.synthesize(SEED, mother, father, BLOOD_OVER_ONE) }
        assertFailsWith<IllegalArgumentException> { synthesizer.synthesize(SEED, mother, father, Double.NaN) }
    }

    @Test
    fun `固定随机流下端点d零全父系d一全母系`() {
        val fixedSynthesizer = GeneticsSynthesizer(GeneticsSeedSource { FixedMechanicRng() })
        val mother = motherSummary()
        val father = fatherSummary()

        val atZero = fixedSynthesizer.synthesize(SEED, mother, father, BLOOD_ZERO)
        val atOne = fixedSynthesizer.synthesize(SEED, mother, father, BLOOD_ONE)

        assertEquals(father.hairHue, atZero.hairHue)
        assertEquals(father.hairSat, atZero.hairSat)
        assertEquals(father.hairLight, atZero.hairLight)
        assertEquals(father.eyeHue, atZero.eyeHue)
        assertEquals(father.bustPotential, atZero.bustPotential)
        assertEquals(father.raceParts, atZero.raceParts)
        assertEquals(father.sensitivityMask, atZero.sensitivityMask)

        assertEquals(mother.hairHue, atOne.hairHue)
        assertEquals(mother.hairSat, atOne.hairSat)
        assertEquals(mother.hairLight, atOne.hairLight)
        assertEquals(mother.eyeHue, atOne.eyeHue)
        assertEquals(mother.bustPotential, atOne.bustPotential)
        assertEquals(mother.raceParts, atOne.raceParts)
        assertEquals(mother.sensitivityMask, atOne.sensitivityMask)
    }

    @Test
    fun `双亲摘要为空部件与掩码时不抛且结果合法`() {
        val empty = ParentSummary(0, 0, 0, 0, 0, emptySet(), 0)
        val descriptor = synthesizer.synthesize(SEED, empty, empty, BLOOD_HALF)
        assertEquals(emptySet<Part>(), descriptor.raceParts)
        assertEquals(0, descriptor.sensitivityMask)
        assertTrue(descriptor.hairHue in AppearanceDescriptor.HUE_MIN..AppearanceDescriptor.HUE_MAX)
        assertTrue(descriptor.eyeHue in AppearanceDescriptor.HUE_MIN..AppearanceDescriptor.HUE_MAX)
        assertTrue(descriptor.hairSat in AppearanceDescriptor.PERCENT_MIN..AppearanceDescriptor.PERCENT_MAX)
    }

    // ---- 测试夹具 ----

    private fun motherSummary(): ParentSummary = ParentSummary(
        hairHue = MOTHER_HAIR_HUE,
        hairSat = MOTHER_HAIR_SAT,
        hairLight = MOTHER_HAIR_LIGHT,
        eyeHue = MOTHER_EYE_HUE,
        bustPotential = MOTHER_BUST,
        raceParts = setOf(Part.EARS, Part.TAIL, Part.HORNS),
        sensitivityMask = SensitivityMask.SKIN or SensitivityMask.EAR or SensitivityMask.NECK,
    )

    private fun fatherSummary(): ParentSummary = ParentSummary(
        hairHue = FATHER_HAIR_HUE,
        hairSat = FATHER_HAIR_SAT,
        hairLight = FATHER_HAIR_LIGHT,
        eyeHue = FATHER_EYE_HUE,
        bustPotential = FATHER_BUST,
        raceParts = setOf(Part.WINGS, Part.FANGS, Part.CLAWS),
        sensitivityMask = SensitivityMask.CHEST or SensitivityMask.WAIST or SensitivityMask.LEG,
    )

    /** 测试专用确定性 LCG 随机流（仅测试源集，主源码不允许自造随机源）。 */
    private class LcgMechanicRng(seed: Long) : MechanicRng {
        private var state: Long = seed

        override fun nextInt(bound: Int): Int {
            require(bound > 0) { "bound 必须为正：$bound" }
            state = state * LCG_MULTIPLIER + LCG_INCREMENT
            return ((state ushr LCG_SHIFT) % bound.toLong()).toInt()
        }

        override fun nextDouble(): Double {
            state = state * LCG_MULTIPLIER + LCG_INCREMENT
            return (state ushr LCG_DOUBLE_SHIFT).toDouble() / LCG_DOUBLE_DIVISOR
        }
    }

    /** 固定出号流：nextInt 恒 0、nextDouble 恒 0，用于端点精确语义钉死。 */
    private class FixedMechanicRng : MechanicRng {
        override fun nextInt(bound: Int): Int = 0.coerceAtMost(bound - 1)

        override fun nextDouble(): Double = 0.0
    }

    /** fork 子进程入口：与本进程使用同一套合成代码与测试 LCG，打印规范字段行。 */
    object GeneticsDeterminismChild {
        @JvmStatic
        fun main(args: Array<String>) {
            try {
                val seed = args[ARG_SEED].toLong()
                val d = args[ARG_D].toDouble()
                val mother = decodeParent(args[ARG_MOTHER])
                val father = decodeParent(args[ARG_FATHER])
                val childSynthesizer = GeneticsSynthesizer(GeneticsSeedSource { s -> LcgMechanicRng(s) })
                val descriptor = childSynthesizer.synthesize(seed, mother, father, d)
                println(CHILD_READY_MARKER)
                println("${FIELD_PREFIX}hairHue=${descriptor.hairHue}")
                println("${FIELD_PREFIX}hairSat=${descriptor.hairSat}")
                println("${FIELD_PREFIX}hairLight=${descriptor.hairLight}")
                println("${FIELD_PREFIX}eyeHue=${descriptor.eyeHue}")
                println("${FIELD_PREFIX}bustPotential=${descriptor.bustPotential}")
                println(
                    "${FIELD_PREFIX}raceParts=${descriptor.raceParts.sortedBy { it.ordinal }
                        .joinToString(PART_SEPARATOR) { it.name }}",
                )
                println("${FIELD_PREFIX}sensitivityMask=${descriptor.sensitivityMask}")
            } catch (t: Throwable) {
                System.err.println("CHILD_FAIL: ${t.javaClass.name}: ${t.message}")
                kotlin.system.exitProcess(CHILD_EXIT_FAILURE)
            }
        }
    }

    companion object {
        private const val SEED: Long = 20261202L
        private const val BLOOD_ZERO: Double = 0.0
        private const val BLOOD_HALF: Double = 0.5
        private const val BLOOD_ONE: Double = 1.0
        private const val BLOOD_NEGATIVE: Double = -0.01
        private const val BLOOD_OVER_ONE: Double = 1.01
        private const val MONOTONIC_SEED_COUNT: Int = 300
        private const val RATE_EPSILON: Double = 1e-9
        private const val INDEX_ZERO: Int = 0
        private const val INDEX_ONE: Int = 1
        private const val INDEX_TWO: Int = 2

        private const val MOTHER_HAIR_HUE: Int = 200
        private const val MOTHER_HAIR_SAT: Int = 85
        private const val MOTHER_HAIR_LIGHT: Int = 80
        private const val MOTHER_EYE_HUE: Int = 120
        private const val MOTHER_BUST: Int = 90
        private const val FATHER_HAIR_HUE: Int = 30
        private const val FATHER_HAIR_SAT: Int = 25
        private const val FATHER_HAIR_LIGHT: Int = 30
        private const val FATHER_EYE_HUE: Int = 280
        private const val FATHER_BUST: Int = 20

        private const val HUE_OVER_MAX: Int = 360
        private const val PERCENT_OVER_MAX: Int = 101
        private const val UNKNOWN_MASK_BIT: Int = 1 shl 7

        private const val FORBIDDEN_JDK_RANDOM: String = "java.util.Random"
        private const val FORBIDDEN_KOTLIN_RANDOM: String = "kotlin.random"

        private const val CHILD_READY_MARKER: String = "GENETICS_CHILD_OK"
        private const val FIELD_PREFIX: String = "GENETICS_FIELD:"
        private const val PART_SEPARATOR: String = "+"
        private const val ARG_SEED: Int = 0
        private const val ARG_D: Int = 1
        private const val ARG_MOTHER: Int = 2
        private const val ARG_FATHER: Int = 3
        private const val CHILD_EXIT_FAILURE: Int = 2
        private const val CHILD_MAIN_FQCN: String =
            "com.eratw.port.core.lineage.genetics.GeneticsSynthesizerTest\u0024GeneticsDeterminismChild"

        private const val LCG_MULTIPLIER: Long = 6364136223846793005L
        private const val LCG_INCREMENT: Long = 1442695040888963407L
        private const val LCG_SHIFT: Int = 33
        private const val LCG_DOUBLE_SHIFT: Int = 11
        private const val LCG_DOUBLE_DIVISOR: Double = 9007199254740992.0

        /** 定位本 lane 主源码目录：测试类输出在 core-vm/build/classes/kotlin/test 下。 */
        fun locateGeneticsSourceDir(): File {
            val codeSource = GeneticsSynthesizerTest::class.java.protectionDomain.codeSource
                ?: error("测试类无 codeSource，无法定位源码目录")
            val classesDir = File(codeSource.location.toURI())
            val moduleDir = generateSequence(classesDir) { it.parentFile }
                .firstOrNull { it.name == "core-vm" }
                ?: error("从 ${classesDir.absolutePath} 向上找不到 core-vm 模块根")
            return File(moduleDir, "src/main/kotlin/com/eratw/port/core/lineage/genetics")
        }

        /** 组装 fork 子进程 classpath：系统 classpath + 测试类/主类/依赖 codeSource 位置。 */
        fun buildChildClasspath(): String {
            val entries = LinkedHashSet<String>()
            System.getProperty("java.class.path")
                .split(File.pathSeparator)
                .filter { it.isNotBlank() }
                .forEach { entries.add(it) }
            addCodeSource(entries, GeneticsSynthesizerTest::class.java)
            addCodeSource(entries, GeneticsSynthesizer::class.java)
            addCodeSource(entries, MechanicRng::class.java)
            addCodeSource(entries, kotlin.Unit::class.java)
            addCodeSource(entries, kotlin.test.Test::class.java)
            addCodeSource(entries, org.junit.jupiter.api.Test::class.java)
            return entries.joinToString(File.pathSeparator)
        }

        private fun addCodeSource(entries: MutableSet<String>, clazz: Class<*>) {
            val location = clazz.protectionDomain.codeSource?.location ?: return
            entries.add(File(location.toURI()).absolutePath)
        }

        fun runForkedChild(seed: Long, mother: ParentSummary, father: ParentSummary, d: Double): String {
            val javaExecutable = if (System.getProperty("os.name").lowercase().contains("win")) {
                "java.exe"
            } else {
                "java"
            }
            val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + javaExecutable)
            assertTrue(javaBin.isFile, "找不到子进程 java 可执行文件：${javaBin.absolutePath}")

            val command = listOf(
                javaBin.absolutePath,
                "-cp",
                buildChildClasspath(),
                CHILD_MAIN_FQCN,
                seed.toString(),
                d.toString(),
                encodeParent(mother),
                encodeParent(father),
            )
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val exitCode = process.waitFor()
            assertEquals(0, exitCode, "fork 子进程退出码非 0；输出：\n$output")
            return output
        }

        fun encodeParent(parent: ParentSummary): String = listOf(
            parent.hairHue,
            parent.hairSat,
            parent.hairLight,
            parent.eyeHue,
            parent.bustPotential,
            parent.raceParts.sortedBy { it.ordinal }.joinToString(PART_SEPARATOR) { it.name },
            parent.sensitivityMask,
        ).joinToString(",")

        fun decodeParent(spec: String): ParentSummary {
            val fields = spec.split(",")
            require(fields.size == PARENT_FIELD_COUNT) {
                "双亲摘要字段数应为 $PARENT_FIELD_COUNT，实际 ${fields.size}：$spec"
            }
            val parts = if (fields[FIELD_PARTS].isBlank()) {
                emptySet()
            } else {
                fields[FIELD_PARTS].split(PART_SEPARATOR).filter { it.isNotBlank() }.map { Part.valueOf(it) }.toSet()
            }
            return ParentSummary(
                hairHue = fields[FIELD_HAIR_HUE].toInt(),
                hairSat = fields[FIELD_HAIR_SAT].toInt(),
                hairLight = fields[FIELD_HAIR_LIGHT].toInt(),
                eyeHue = fields[FIELD_EYE_HUE].toInt(),
                bustPotential = fields[FIELD_BUST].toInt(),
                raceParts = parts,
                sensitivityMask = fields[FIELD_MASK].toInt(),
            )
        }

        fun parseChildDescriptor(output: String): AppearanceDescriptor {
            val fields = mutableMapOf<String, String>()
            output.lineSequence().forEach { line ->
                if (line.startsWith(FIELD_PREFIX)) {
                    val body = line.removePrefix(FIELD_PREFIX)
                    val equals = body.indexOf('=')
                    require(equals > 0) { "子进程字段行格式错误：$line" }
                    fields[body.substring(0, equals)] = body.substring(equals + 1)
                }
            }
            fun intField(key: String): Int = fields.getValue(key).toInt()
            val parts = fields.getValue("raceParts")
                .split(PART_SEPARATOR)
                .filter { it.isNotBlank() }
                .map { Part.valueOf(it) }
                .toSet()
            return AppearanceDescriptor(
                hairHue = intField("hairHue"),
                hairSat = intField("hairSat"),
                hairLight = intField("hairLight"),
                eyeHue = intField("eyeHue"),
                bustPotential = intField("bustPotential"),
                raceParts = parts,
                sensitivityMask = intField("sensitivityMask"),
            )
        }

        private const val PARENT_FIELD_COUNT: Int = 7
        private const val FIELD_HAIR_HUE: Int = 0
        private const val FIELD_HAIR_SAT: Int = 1
        private const val FIELD_HAIR_LIGHT: Int = 2
        private const val FIELD_EYE_HUE: Int = 3
        private const val FIELD_BUST: Int = 4
        private const val FIELD_PARTS: Int = 5
        private const val FIELD_MASK: Int = 6
    }
}

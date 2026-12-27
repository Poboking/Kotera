package com.kotera.port.render.frame

import com.kotera.port.boot.BootPlayChain
import com.kotera.port.boot.GameRoot981
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.core.sql.RealSqlDriver
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.render.adapter.ConsoleFeed
import com.kotera.port.render.view.ConsoleScreen
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * J6：片段控件的提交值必须与入口按钮的提交值同源，写回后引擎字段逐位相同。
 *
 * ## 判据
 *
 * 同一份编译产物（[BootPlayChain.prepare] 只编一次）、同一脚本、同一随机种子，跑两遍真实 4.981 语料：
 *
 * - 路 A = 生产原版路径：每次等待点直接提交第一个 `ConsoleOption.submitValue`（不经过提取器）；
 * - 路 B = 混合 UI 路径：把行缓冲泵进 [ConsoleScreen]，用真实 [FragmentExtractor.extract] 取控件，
 *   按「提交值等于本轮选中选项值」筛到那个 [FragmentControl]，提交 `control.submitValue`。
 *
 * 两路在每个等待点各做一次全字段快照（CHARANUM + BASE/MAXBASE/CFLAG/TALENT/ABL/EXP/CSTR），
 * 按步序逐字段比对；同时记录「提取器确实物化出了该按钮」的保真证据（路 B），
 * 证明对拍不是拿同一条原版串糊过去的。
 *
 * 语料缺失时用 JUnit 假设跳过；有语料时绝不跳过（[GameRoot981.load] 只认显式根）。
 */
class J6FieldParityTest {

    @Test
    fun extractedSubmitValuesWriteBackTheSameFields() {
        val gameRoot = GameRoot981.load()
        assumeTrue(gameRoot != null, "KOTERA_GAMEDIR 未就绪：跳过真实 4.981 语料 J6 对拍")
        val root = requireNotNull(gameRoot)
        val prepared = BootPlayChain.prepare()

        val original = Runner("A-原版按钮", extract = false)
        val hybrid = Runner("B-提取器控件", extract = true)
        val outcomeA = runOnce(root, prepared, original, "a")
        val outcomeB = runOnce(root, prepared, hybrid, "b")

        assertNull(outcomeA.error, "路 A 驱动异常：stoppedBy=${outcomeA.stoppedBy} codeEe=${outcomeA.codeEe}")
        assertNull(outcomeB.error, "路 B 驱动异常：stoppedBy=${outcomeB.stoppedBy} codeEe=${outcomeB.codeEe}")
        println(
            "[J6] A: steps=${original.steps.size} stoppedBy=${outcomeA.stoppedBy} roundTrips=${outcomeA.roundTrips} " +
                "B: steps=${hybrid.steps.size} evidence=${hybrid.evidence.size} misses=${hybrid.misses.size} " +
                "textOnly=${hybrid.textOnly.size} offScreen=${hybrid.offScreen.size}",
        )
        assertEquals(outcomeA.stoppedBy, outcomeB.stoppedBy, "两路必须由同一原因收口（步进轨迹一致）")
        assertEquals(
            original.steps.size,
            hybrid.steps.size,
            "两路等待点数必须一致：A=${original.steps.size} B=${hybrid.steps.size}",
        )
        assertTrue(original.steps.size >= MIN_STEPS, "等待点太少（${original.steps.size}），对拍没有覆盖力")
        assertTrue(hybrid.misses.isEmpty(), "路 B 有 ${hybrid.misses.size} 个等待点没物化出选中按钮：" + hybrid.misses.take(MAX_ITEMS))
        assertTrue(
            hybrid.evidence.size >= MIN_FIDELITY_STEPS,
            "保真证据步数太少：${hybrid.evidence.size} < $MIN_FIDELITY_STEPS",
        )

        val diffs = mutableListOf<String>()
        for (index in original.steps.indices) {
            diffOf(original.steps[index], hybrid.steps[index], diffs)
            if (diffs.size >= MAX_ITEMS * 4) break
        }
        assertTrue(diffs.isEmpty(), "两路字段必须逐位相同：" + diffs.take(MAX_ITEMS))
        val changedSteps = original.steps.zipWithNext().count { (a, b) ->
            a.read.ints.contentHashCode() != b.read.ints.contentHashCode()
        }
        assertTrue(
            changedSteps > 0,
            "整场没有任何字段变化：说明点击没有写回，这组对拍不成立。" +
                "keys=${original.steps.map { it.functionKey }.distinct()} states=${outcomeA.statesVisited} " +
                "changedSteps=$changedSteps",
        )

        println(
            "[J6] steps=${original.steps.size} fidelity=${hybrid.evidence.size} misses=${hybrid.misses.size} " +
                "textOnly=${hybrid.textOnly.size} " +
                "charas=${original.steps.last().read.charaCount} stoppedBy=${outcomeA.stoppedBy}",
        )
        hybrid.evidence.take(MAX_ITEMS).forEach { println("[J6] $it") }
    }

    /** 跑一遍：独立 SQL 沙盒（两路不共用落盘状态）、独立 fresh store、同一种子。 */
    private fun runOnce(
        gameRoot: Path,
        prepared: BootPlayChain.Prepared,
        runner: Runner,
        slot: String,
    ): BootPlayChain.Outcome {
        val sqlRoot = Path.of("build", SQL_ROOT, slot).toAbsolutePath().normalize()
        Files.createDirectories(sqlRoot)
        stagePluginAssets(gameRoot, sqlRoot)
        return BootPlayChain.run(
            prepared = prepared,
            drive = BootPlayChain.Drive(
                inputs = INPUTS,
                rounds = ROUNDS,
                sqlDriver = RealSqlDriver(sqlRoot),
                hooks = BootPlayChain.Hooks(decide = runner::decide, onWait = runner::onWait),
            ),
        )
    }

    /** 把语料 plugins 下的库/XML 镜像进沙盒：SQL_CONNECT 的相对路径按驱动根解析，语料目录只读。 */
    private fun stagePluginAssets(gameRoot: Path, sqlRoot: Path) {
        val source = gameRoot.resolve("plugins")
        if (!Files.isDirectory(source)) return
        val target = sqlRoot.resolve("plugins")
        Files.createDirectories(target)
        Files.list(source).use { stream ->
            stream.forEach { file ->
                val name = file.fileName.toString()
                if (name.endsWith(".db") || name.endsWith(".xml")) {
                    Files.copy(file, target.resolve(name), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    /** 一路的等待点逻辑：A 只看原版选项，B 还要真实提取一遍控件。 */
    private inner class Runner(private val label: String, private val extract: Boolean) {

        /** 每个等待点的全字段快照（按时间序）。 */
        val steps = mutableListOf<Snapshot>()

        /** 路 B：提取器物化出选中按钮的证据行。 */
        val evidence = mutableListOf<String>()

        /** 路 B：没物化出选中按钮的等待点。 */
        val misses = mutableListOf<String>()

        /** 路 B：整屏没有可点控件的等待点（只在日志里留痕，不算漏物化）。 */
        val textOnly = mutableListOf<String>()

        /** 路 B：目标按钮已滚出可视区的等待点（两路都落回原版串，不算漏物化）。 */
        val offScreen = mutableListOf<String>()

        /** 本轮要提交的值（路 B 由控件给出）。 */
        private val chosen = ConcurrentHashMap<BootPlayChain.Sample, String>()

        /** 每个等待点选中的原版提交值（两路用同一确定性规则，从原版选项表里挑）。 */
        private val targets = ConcurrentHashMap<BootPlayChain.Sample, String>()

        /** 选项轮转游标：两路等待点顺序一致 ⇒ 选中的原版串逐位相同。 */
        private var cursor = 0

        /** 代理线程取下一次提交值；返回 null 表示交给脚本/缺省口径。 */
        fun decide(sample: BootPlayChain.Sample): String? {
            val target = targets[sample] ?: return null
            return if (extract) awaitChosen(sample) ?: target else target
        }

        /** 路 B 等 VM 线程把本等待点物化出的控件提交值送过来（超时记 miss）。 */
        private fun awaitChosen(sample: BootPlayChain.Sample): String? {
            val deadline = System.nanoTime() + DECISION_TIMEOUT_NS
            while (System.nanoTime() < deadline) {
                chosen[sample]?.let { return it }
                Thread.sleep(1)
            }
            misses += "超时未取到决策：phase=${sample.phase} key=${sample.functionKey}"
            return null
        }

        /** VM 线程等待点：先做全字段快照，路 B 再提取控件并记账。 */
        fun onWait(store: VariableStore, sample: BootPlayChain.Sample, sink: LineBufferConsoleSink) {
            steps += snapshotOf(store, sample)
            // 无选项的等待点（SYSTEM_TITLE 的开场按任意键、纯文本 ASK_CHOICES 等）本来就没有按钮可点，
            // 两路都会回落到脚本/缺省提交，不构成「提取器没物化」的证据，故不计 miss。
            if (sample.optionValues.isEmpty()) return
            // 逐等待点轮转选项：既避免「永远点第一个」在原地打转（字段一次都不变），
            // 又保证两路在同一等待点选中同一个原版串。
            val target = pickTarget(sample)
            if (extract) recordExtraction(sample, sink, target)
        }

        /** 选中本等待点的原版提交值（两路同一规则、同一游标，保证逐位相同）。 */
        private fun pickTarget(sample: BootPlayChain.Sample): String {
            val target = sample.optionValues[cursor++ % sample.optionValues.size]
            targets[sample] = target
            return target
        }

        /** 路 B：物化一屏控件并记账；无论命中与否都写 chosen，保证两路轨迹一致。 */
        private fun recordExtraction(
            sample: BootPlayChain.Sample,
            sink: LineBufferConsoleSink,
            target: String,
        ) {
            val (screen, extracted) = materialize(sample, sink)
            // 整屏没有任何可点控件（开场按任意键、纯文本选择支、只印选项标签不印按钮）：此时混合 UI
            // 不产出可命中片段，也就没有「控件提交值」可对拍，不算提取器漏物化。
            if (extracted.isEmpty()) {
                textOnly += "phase=${sample.phase} key=${sample.functionKey} target=$target"
                chosen[sample] = target
                return
            }
            // 原版选项表是「当前世代的全部按钮」，包含已滚出可视区的行；混合 UI 只能点到屏上那一屏。
            // 目标不在可视按钮里 ⇒ 不是提取器漏物化，两路都落回原版串（轨迹仍一致）。
            if (target !in visibleSubmits(screen, extracted)) {
                offScreen += "phase=${sample.phase} key=${sample.functionKey} target=$target"
                chosen[sample] = target
                return
            }
            val control = extracted.firstOrNull { it.submitValue == target }
            if (control == null) {
                misses += "未物化：phase=${sample.phase} key=${sample.functionKey} target=$target " +
                    "controls=${extracted.size} subs=${extracted.map { it.submitValue }}"
            } else {
                evidence += "$label phase=${sample.phase} key=${sample.functionKey} label=${control.label} " +
                    "role=${control.role} row=${control.rowInFragment} submit=${control.submitValue}"
            }
            // 物化失败也照样提交原版串，保证两路轨迹仍可对拍（miss 单独记账，不掩盖）。
            chosen[sample] = control?.submitValue ?: target
        }

        /** 屏上真正可点的提交值：提取器控件 ∪ 活屏按钮命中表。 */
        private fun visibleSubmits(screen: ConsoleScreen, extracted: List<FragmentControl>): Set<String> {
            val submits = extracted.mapTo(HashSet()) { it.submitValue }
            screen.buttons.all().mapTo(submits) { it.value.toString() }
            return submits
        }

        /** 把行缓冲泵成屏，按生产帧同口径重建指纹后跑真提取器，返回屏与全部控件。 */
        private fun materialize(
            sample: BootPlayChain.Sample,
            sink: LineBufferConsoleSink,
        ): Pair<ConsoleScreen, List<FragmentControl>> {
            val screen = ConsoleScreen(
                clientWidth = sink.clientWidth,
                maxLog = SCREEN_MAX_LOG,
                heightLines = SCREEN_HEIGHT,
            )
            ConsoleFeed(sink, screen).pump()
            val controls = FragmentExtractor.extract(screen, screenKeyOf(screen, sample.functionKey.orEmpty()))
                .flatMap { it.controls }
            return screen to controls
        }
    }

    /** 一步的快照：等待点上下文 + 读到的全字段。 */
    private class Snapshot(val phase: String, val functionKey: String?, val read: Read)

    /** 一步读到的全部字段：固定读取顺序 + 每族长度，便于把下标还原成变量名。 */
    private class Read(
        val charaNum: Long,
        val charaCount: Int,
        val families: List<Family>,
        val ints: LongArray,
        val strs: List<String>,
    )

    /** 一个整数变量族在本步的读取形状。 */
    private data class Family(val name: String, val charas: Int, val length: Int)

    /** 逐字段比对两个快照，把差异格式化成「变量[角色,元素] A=x B=y」。 */
    private fun diffOf(left: Snapshot, right: Snapshot, sink: MutableList<String>) {
        val a = left.read
        val b = right.read
        if (a.charaNum != b.charaNum) sink += "CHARANUM A=${a.charaNum} B=${b.charaNum}"
        if (a.charaCount != b.charaCount) sink += "charaCount A=${a.charaCount} B=${b.charaCount}"
        if (left.functionKey != right.functionKey) {
            sink += "functionKey A=${left.functionKey} B=${right.functionKey}"
        }
        if (a.families != b.families || a.ints.size != b.ints.size) {
            sink += "shape A=${a.families}/ints=${a.ints.size} B=${b.families}/ints=${b.ints.size}"
            return
        }
        diffInts(a, b, sink)
        diffStrs(a, b, sink)
    }

    /** 整数族逐格比对：只在下标不同处记一行，避免整表刷屏。 */
    private fun diffInts(a: Read, b: Read, sink: MutableList<String>) {
        if (a.ints.contentEquals(b.ints)) return
        var index = 0
        for (family in a.families) {
            val span = family.charas * family.length
            for (cell in 0 until span) {
                val left = a.ints[index + cell]
                val right = b.ints[index + cell]
                if (left != right) {
                    sink += "${family.name}[${cell / family.length},${cell % family.length}] A=$left B=$right"
                }
            }
            index += span
        }
    }

    /** 字符串族逐格比对（CSTR 按角色 × 元素摊平）。 */
    private fun diffStrs(a: Read, b: Read, sink: MutableList<String>) {
        if (a.strs == b.strs) return
        val count = minOf(a.strs.size, b.strs.size)
        for (cell in 0 until count) {
            if (a.strs[cell] != b.strs[cell]) {
                sink += "CSTR[$cell] A=${a.strs[cell]} B=${b.strs[cell]}"
            }
        }
        if (a.strs.size != b.strs.size) {
            sink += "cstrSize A=${a.strs.size} B=${b.strs.size}"
        }
    }

    /** 读一次全字段：CHARANUM + 六个整数族 + CSTR（长度按当前注册表口径现读）。 */
    private fun snapshotOf(store: VariableStore, sample: BootPlayChain.Sample): Snapshot {
        val charaCount = store.characters.count
        val families = INT_FAMILIES.map { Family(it, charaCount, store.getLength(it, 0)) }
        val ints = LongArray(families.sumOf { it.charas * it.length })
        var cursor = 0
        for (family in families) {
            for (chara in 0 until family.charas) {
                for (elem in 0 until family.length) {
                    ints[cursor++] = store.readInt(family.name, longArrayOf(chara.toLong(), elem.toLong()))
                }
            }
        }
        val cstrLength = store.getLength(CSTR, 0)
        val strs = ArrayList<String>(charaCount * cstrLength)
        for (chara in 0 until charaCount) {
            for (elem in 0 until cstrLength) {
                strs += store.readStr(CSTR, longArrayOf(chara.toLong(), elem.toLong()))
            }
        }
        return Snapshot(
            phase = sample.phase,
            functionKey = sample.functionKey,
            read = Read(
                charaNum = store.readInt("CHARANUM", LongArray(0)),
                charaCount = charaCount,
                families = families,
                ints = ints,
                strs = strs,
            ),
        )
    }

    /** 按活屏的按钮命中表重建屏指纹（与生产帧同口径，见 FragmentExtractorMainLoopTest）。 */
    private fun screenKeyOf(screen: ConsoleScreen, functionKey: String): ScreenKey {
        val texts = screen.snapshotText()
        val offset = screen.hitRowBase - screen.visibleRowBase
        val controls = Array(texts.size) { mutableListOf<ScreenRowControl>() }
        for (target in screen.buttons.all()) {
            val row = target.row + offset
            if (row in texts.indices) {
                controls[row] += ScreenRowControl(
                    label = target.label.orEmpty(),
                    submitValue = target.value.toString(),
                    colStart = target.colStart,
                    colEnd = target.colEnd,
                )
            }
        }
        return ScreenKeyBuilder.build(
            functionKey,
            texts.mapIndexed { index, text -> ScreenRow(text, controls[index]) },
        )
    }

    private companion object {
        /** 对拍覆盖的整数变量族（1 维：角色 × 元素）。 */
        val INT_FAMILIES = listOf("BASE", "MAXBASE", "CFLAG", "TALENT", "ABL", "EXP")

        /** 字符串族：只比 CSTR（名字类变量由 CSV 装载，不属写回面）。 */
        const val CSTR = "CSTR"

        /** 输入脚本：RECON-HYBRID-W3-RUNTIME-SCREENS §1.1 的开局链，28 项走完设定页。 */
        const val INPUTS = "0,0,0,0,999,1001,1001,1001,9999,0,0,3,1999,0,100,0," +
            "0,0,0,0,0,0,100,403,0,0,0,0,0,0"

        /** 目标往返数：够穿过开局并进入可交互循环。 */
        const val ROUNDS = 120

        /** 等待点下限：太少的对拍没有覆盖力。 */
        const val MIN_STEPS = 20

        /** 保真证据下限：至少若干步提取器真的物化出了选中按钮。 */
        const val MIN_FIDELITY_STEPS = 3

        /** SQL 沙盒根（两路各一个子目录）。 */
        const val SQL_ROOT = "j6-field-parity-sql"

        /** 泵成的屏保留的日志行数。 */
        const val SCREEN_MAX_LOG = 400

        /** 泵成的屏可见行数（真机横屏的宽屏可见区）。 */
        const val SCREEN_HEIGHT = 60

        /** 等待提取结果的超时（喂入线程等 VM 线程写完当帧提取结果）。 */
        const val DECISION_TIMEOUT_NS = 5_000_000_000L

        /** 失败信息里最多列的条目数。 */
        const val MAX_ITEMS = 12
    }
}

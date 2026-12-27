package com.kotera.port.core.patch

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `RT2MANIFEST/10` 的 `hook-targets` 侧表（CONTRACT-HOOKGLOB1 §3 组长裁决口径）。
 *
 * 判据：① 全缺省 selector 的产物与 `/9` 逐字节相同（S12）；② 含 selector 的组合往返逐字段
 * 相等且声明序保真；③ `/3` 至 `/9` 解码后 `minMatches` / `allowEmpty` 全取缺省；④ 越界 /
 * 重复 / 缺段 / 段尾错 / 缺省补丁 / 空侧表一律 [ManifestFormatException] 且消息可定位；
 * ⑤ `/10` = `/9` 同内容前缀 + 末尾追加段，decode 再 encode 逐字节稳定。
 */
class ManifestCodecHookSelectorTest {

    // ------------------------------------------------------------------ 夹具

    private fun text(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

    private fun text(d: ModuleDescriptor): String = text(ManifestCodec.encode(d))

    private fun bytes(t: String): ByteArray = t.toByteArray(Charsets.UTF_8)

    private fun lines(d: ModuleDescriptor): MutableList<String> = splitLines(text(d))

    private fun splitLines(t: String): MutableList<String> = t.split("\n").dropLast(1).toMutableList()

    private fun joined(ls: List<String>): String = ls.joinToString("\n", postfix = "\n")

    private fun hex(value: String): String =
        value.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    private fun hook(key: String, phase: HookPhase = HookPhase.PREFIX): HookDeclaration =
        HookDeclaration(targetKey = key, phase = phase)

    /** 声明字段单点覆盖；拆成链式扩展是为了不让 [hook] 触发 LongParameterList。 */
    private fun HookDeclaration.pri(priority: Int): HookDeclaration = copy(priority = priority)

    private fun HookDeclaration.mut(
        mayMutateArgs: Boolean = false,
        mayMutateReturn: Boolean = false,
    ): HookDeclaration = copy(mayMutateArgs = mayMutateArgs, mayMutateReturn = mayMutateReturn)

    private fun HookDeclaration.onFail(runOnFailure: Boolean = false): HookDeclaration =
        copy(runOnFailure = runOnFailure)

    private fun HookDeclaration.sel(minMatches: Int = 1, allowEmpty: Boolean = false): HookDeclaration =
        copy(minMatches = minMatches, allowEmpty = allowEmpty)

    /** 带屏侧车指针的描述符（与 `/9` 基线同内容，selector 全缺省 ⇒ 应落 `/9`）。 */
    private fun withScreens(vararg hooks: HookDeclaration): ModuleDescriptor = ModuleDescriptor(
        packageId = PKG,
        hookDeclarations = hooks.toList(),
        screenManifest = ScreenManifestRef("$PKG.screens", SHA),
    )

    /** `hook-targets` 段体（不含 `@hook-targets` 头行与段尾 `/`）。 */
    private fun sideTableBody(t: String): List<String> {
        val ls = splitLines(t)
        val head = ls.indexOf("@hook-targets")
        assertTrue(head >= 0, "缺 @hook-targets 段：\n$t")
        val tail = tailAfter(ls, head)
        assertTrue(tail > head, "缺 hook-targets 段尾：\n$t")
        return ls.subList(head + 1, tail).toList()
    }

    /** 段头之后的第一个段尾 `/` 行下标（找不到返回 -1）。 */
    private fun tailAfter(ls: List<String>, head: Int): Int =
        (head + 1 until ls.size).firstOrNull { ls[it] == "/" } ?: -1

    /** 手写的 `/9` 基线字节（不经过编码器：独立于被测实现的结构断言）。 */
    private fun golden9(): String {
        val out = ArrayList<String>()
        out += "RT2MANIFEST/9"
        out += "@meta"
        out += "S" + hex(PKG)
        // version / displayName / author / description：空串 = 裸 S
        out += listOf("S", "S", "S", "S")
        out += "/"
        for (name in listOf(
            "requires", "load-after", "external-calls", "override-functions", "global-dims",
            "private-dims", "csv-patches", "csv-value-patches", "entity-refs",
            "component-schemas", "entity-archetypes", "relationship-schemas",
        )) {
            out += listOf("@$name", "I0", "/")
        }
        out += listOf(
            "@hooks", "I2",
            "S" + hex("ON_TURN"), "E" + hex("PREFIX"), "I1", "B1", "B0", "B0",
            "S" + hex("EVENTTURNEND"), "E" + hex("POSTFIX"), "I0", "B0", "B1", "B1",
            "/",
            "@interaction-hooks", "I0", "/",
            "@phase-jobs", "I0", "/",
            "@exported-macros", "I0", "/",
            "@artifact-sha256", "S", "/",
            "@settings", "I0", "/",
            "@min-api", "I0", "/",
            "@declaration-positions", "I0", "/",
            "@write-grants", "I0", "/",
            "@screens", "S" + hex("$PKG.screens"), "S" + hex(SHA), "/",
        )
        return joined(out)
    }

    // ------------------------------------------------------------------ ① 字节不变

    /**
     * 判据 ①（S12）：hooks 段 0 条 selector 时编码产物与手写的 `/9` 基线逐字节相同，
     * 且解码取缺省值。断言对象 = [golden9] 的固定行序（不经过编码器生成）。
     */
    @Test
    fun `全缺省 selector 的产物与 9 档基线逐字节相同`() {
        val d = withScreens(
            hook("ON_TURN").pri(1).mut(mayMutateArgs = true),
            hook("EVENTTURNEND", HookPhase.POSTFIX).mut(mayMutateReturn = true).onFail(true),
        )
        val expected = golden9()
        assertEquals("RT2MANIFEST/9", splitLines(text(d))[0], "全缺省 selector 不得升 /10")
        assertContentEquals(bytes(expected), ManifestCodec.encode(d), "无 selector 的产物必须逐字节不变")
        val back = ManifestCodec.decode(bytes(expected))
        assertEquals(d.hookDeclarations, back.hookDeclarations)
        assertEquals(1, back.hookDeclarations[0].minMatches)
        assertFalse(back.hookDeclarations[0].allowEmpty)
    }

    // ------------------------------------------------------------------ ② 往返

    /**
     * 判据 ②：selector 多组合往返逐字段相等；`hooks` 段记录宽度仍是 6 值（侧表不改记录宽），
     * 侧表内容与下标对应关系保声明序。
     */
    @Test
    fun `含 selector 的 10 档往返逐字段相等且声明序保真`() {
        val hooks = listOf(
            hook("FIRST_TURN"),
            hook("SECOND_TURN").sel(minMatches = 0, allowEmpty = true),
            hook("THIRD_TURN").sel(minMatches = 3),
            hook("FOURTH_TURN", HookPhase.POSTFIX).pri(2),
            hook("FIFTH_TURN").mut(mayMutateArgs = true).sel(minMatches = 0, allowEmpty = true),
            hook("SIXTH_TURN").sel(minMatches = 3),
        )
        val d = withScreens(*hooks.toTypedArray())
        val ls = lines(d)
        assertEquals("RT2MANIFEST/10", ls[0], "有非缺省 selector ⇒ /10")

        // hooks 段仍是 6 值记录（下标 / 回填只走侧表），段体逐字节不变
        val hooksHead = ls.indexOf("@hooks")
        val hooksTail = tailAfter(ls, hooksHead)
        assertEquals(1 + HOOK_RECORD_VALUES * hooks.size, hooksTail - hooksHead - 1, "hooks 段不得加宽")

        // 侧表：计数 + 只列非缺省声明（下标 1/2/4/5），值序 = 下标、minMatches、allowEmpty
        assertEquals(
            listOf(
                "I4",
                "I1", "I0", "B1",
                "I2", "I3", "B0",
                "I4", "I0", "B1",
                "I5", "I3", "B0",
            ),
            sideTableBody(text(d)),
        )

        val back = ManifestCodec.decode(ManifestCodec.encode(d))
        assertEquals(hooks.map { it.targetKey }, back.hookDeclarations.map { it.targetKey }, "声明序保真")
        assertEquals(hooks, back.hookDeclarations, "逐字段相等")
        assertContentEquals(ManifestCodec.encode(d), ManifestCodec.encode(back), "decode 再 encode 稳定")
    }

    // ------------------------------------------------------------------ ③ 旧档缺省

    /**
     * 判据 ③：`/3` 至 `/9` 各档解码后 `minMatches` 全 1、`allowEmpty` 全 false
     * （hooks 段读侧与版本无关，同一分支）。
     */
    @Test
    fun `旧档 3 至 9 解码后 selector 字段全取缺省`() {
        val fixtures = listOf(
            "RT2MANIFEST/3" to ModuleDescriptor(packageId = PKG, hookDeclarations = listOf(hook("ON_TURN"))),
            "RT2MANIFEST/4" to ModuleDescriptor(
                packageId = PKG,
                hookDeclarations = listOf(hook("ON_TURN")),
                displayName = "显示名",
            ),
            "RT2MANIFEST/5" to ModuleDescriptor(
                packageId = PKG,
                hookDeclarations = listOf(hook("ON_TURN")),
                settings = listOf(BoolSettingDeclaration("auto_save")),
            ),
            "RT2MANIFEST/6" to ModuleDescriptor(
                packageId = PKG,
                hookDeclarations = listOf(hook("ON_TURN")),
                minApi = 3,
            ),
            "RT2MANIFEST/7" to ModuleDescriptor(
                packageId = PKG,
                hookDeclarations = listOf(hook("ON_TURN")),
                declarationPositions = mapOf("hook:ON_TURN" to "mod.kt:1"),
            ),
            "RT2MANIFEST/8" to ModuleDescriptor(
                packageId = PKG,
                hookDeclarations = listOf(hook("ON_TURN")),
                writeGrants = listOf(WriteGrantDeclaration("FLAG")),
            ),
            "RT2MANIFEST/9" to withScreens(hook("ON_TURN")),
        )
        for ((magic, d) in fixtures) {
            val encoded = ManifestCodec.encode(d)
            assertEquals(magic, splitLines(text(encoded))[0], "版本判定")
            assertFalse(text(encoded).contains("@hook-targets"), "$magic 不得带侧表段")
            val back = ManifestCodec.decode(encoded)
            assertEquals(1, back.hookDeclarations.size, magic)
            for (h in back.hookDeclarations) {
                assertEquals(1, h.minMatches, "$magic 的 minMatches 必须取缺省 1")
                assertFalse(h.allowEmpty, "$magic 的 allowEmpty 必须取缺省 false")
            }
        }
    }

    // ------------------------------------------------------------------ ④ 坏档

    /** 判据 ④：`/10` 侧表的下标越界带行号拒载。 */
    @Test
    fun `侧表下标越界时拒载并指出下标`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        ls[head + 2] = "I9"
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(ls))) }
        assertTrue(e.message!!.contains("下标越界"), e.message)
        assertTrue(e.message!!.contains("I9") || e.message!!.contains("9"), e.message)
    }

    /** 判据 ④：`/10` 侧表下标重复（同一 `hooks` 声明被补两次）拒载。 */
    @Test
    fun `侧表下标重复时拒载`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        // 两条补丁的下标行分别是 head+2 与 head+5，把后者改成与前者相同
        ls[head + 5] = ls[head + 2]
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(ls))) }
        assertTrue(e.message!!.contains("重复") || e.message!!.contains("严格升序"), e.message)
    }

    /** 判据 ④：`/10` 缺 `hook-targets` 段（段表严格期望，缺段即拒，报截断）。 */
    @Test
    fun `10 档缺侧表段时拒载`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        val tail = tailAfter(ls, head)
        val broken = ls.subList(0, head) + ls.subList(tail + 1, ls.size)
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(broken))) }
        assertTrue(e.message!!.contains("截断"), e.message)
    }

    /** 判据 ④：`/10` 侧表段头错位（段名不符）拒载，消息点名期望段名。 */
    @Test
    fun `10 档侧表段头错位时拒载`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        ls[head] = "@hook-target"
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(ls))) }
        assertTrue(e.message!!.contains("@hook-targets"), e.message)
    }

    /** 判据 ④：`/10` 侧表段尾错（写 `B0` 而非 `/`）拒载。 */
    @Test
    fun `侧表段尾错时拒载`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        val tail = tailAfter(ls, head)
        ls[tail] = "B0"
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(ls))) }
        assertTrue(e.message!!.contains("段尾"), e.message)
    }

    /** 判据 ④：`/10` 侧表计数为 0 拒载（`/10` 的定义就是至少一条非缺省补丁）。 */
    @Test
    fun `侧表计数为零时拒载`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        val tail = tailAfter(ls, head)
        val broken = ls.subList(0, head + 1) + listOf("I0", "/") + ls.subList(tail + 1, ls.size)
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(broken))) }
        assertTrue(e.message!!.contains("计数为 0"), e.message)
    }

    /** 判据 ④：`/10` 侧表写缺省补丁（写侧从不产）拒载，保证字节形唯一。 */
    @Test
    fun `侧表写缺省补丁时拒载`() {
        val ls = tenLines()
        val head = ls.indexOf("@hook-targets")
        ls[head + 2] = "I0"
        ls[head + 3] = "I1"
        ls[head + 4] = "B0"
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes(joined(ls))) }
        assertTrue(e.message!!.contains("缺省补丁"), e.message)
    }

    // ------------------------------------------------------------------ ⑤ 前缀 + 尾部

    /**
     * 判据 ⑤：`/10` 去掉末尾侧表块、首行换回 `/9` 后与同内容 `/9` 全文逐字节相同
     * （= 前缀段零变化），且 decode 再 encode 稳定。
     */
    @Test
    fun `10 档前缀字节与 9 档一致只在末尾多侧表段`() {
        val base = withScreens(hook("A_TURN"), hook("B_TURN", HookPhase.POSTFIX).pri(2))
        val patched = withScreens(
            hook("A_TURN"),
            hook("B_TURN", HookPhase.POSTFIX).pri(2).sel(minMatches = 2),
        )
        val t9 = text(base)
        val t10 = text(patched)
        val ls = splitLines(t10)
        val head = ls.indexOf("@hook-targets")
        assertTrue(head > 0, "有非缺省 selector ⇒ 必须有侧表段")
        val withoutBlock = ls.subList(0, head)
        assertEquals("RT2MANIFEST/10", withoutBlock[0])
        assertEquals(t9, joined(listOf("RT2MANIFEST/9") + withoutBlock.subList(1, withoutBlock.size)))
        assertEquals(t10, text(ManifestCodec.decode(ManifestCodec.encode(patched))))
    }

    /**
     * `/10` 的无屏侧车形（裁决未覆盖的必要细节）：段表由版本唯一确定 ⇒ `screens` 段恒在场，
     * 无侧车时写单行 `Z`（`/9` 不接受该形），读侧回填为 null。
     */
    @Test
    fun `无屏侧车的 10 档 screens 段写单行 Z 且往返保真`() {
        val d = ModuleDescriptor(
            packageId = PKG,
            hookDeclarations = listOf(hook("A_TURN").sel(minMatches = 2)),
        )
        val ls = lines(d)
        assertEquals("RT2MANIFEST/10", ls[0])
        val screens = ls.indexOf("@screens")
        assertEquals("Z", ls[screens + 1], "无侧车 ⇒ screens 段写单行 Z")
        assertEquals("/", ls[screens + 2])
        val back = ManifestCodec.decode(ManifestCodec.encode(d))
        assertNull(back.screenManifest)
        assertEquals(2, back.hookDeclarations[0].minMatches)
        assertContentEquals(ManifestCodec.encode(d), ManifestCodec.encode(back))
    }

    /** `/10` 接入后两处版本文案都点名 /10（老内核 fail-closed 的升级路径）。 */
    @Test
    fun `版本拒载文案补上 10 档与升级路径`() {
        val e1 = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes("RT2MANIFEST/1\n")) }
        assertTrue(e1.message!!.contains("RT2MANIFEST/10"), e1.message)
        assertTrue(e1.message!!.contains("请用 /3 至 /11 的编码器重出 Manifest"), e1.message)
        // `/11` 是当前最高档，**不再被拒载**：首行过 magic 闸后才在段校验处打回（截断）。
        // 这一段钉的是「拒载文案只针对被淘汰的旧档」，别写成「所有非 /3 档都拒」。
        val e11 = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(bytes("RT2MANIFEST/11\n")) }
        assertFalse(
            e11.message!!.contains("已拒载"),
            "最高档不该报「已拒载」：${e11.message}",
        )
    }

    // ------------------------------------------------------------------ 内部

    /** 三条声明、下标 1 / 2 带非缺省 selector 的 `/10` 行表（坏档用基线）。 */
    private fun tenLines(): MutableList<String> {
        val d = withScreens(
            hook("A_TURN"),
            hook("B_TURN").sel(minMatches = 2),
            hook("C_TURN").sel(minMatches = 3),
        )
        return lines(d)
    }

    private companion object {
        /** 测试用包名（全小写点分，模块命名空间口径）。 */
        const val PKG = "mod.hooksel"

        /** 合法 64 位小写 hex 摘要（只用于过格式闸，不校验内容）。 */
        const val SHA = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

        /** `hooks` 段一条记录的字段数（targetKey/phase/priority/3 个布尔）。 */
        const val HOOK_RECORD_VALUES = 6
    }
}

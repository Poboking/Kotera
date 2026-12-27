package com.kotera.port.core.vars

import com.kotera.port.core.entity.EntityIdCodec
import com.kotera.port.core.entity.ICharaSlotProjector
import com.kotera.port.core.expr.Expr
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.fn.BuiltinEvalContext
import com.kotera.port.core.fn.BuiltinHost
import com.kotera.port.core.sem.ExecContext
import com.kotera.port.core.sem.FakeConsoleSink
import com.kotera.port.core.sem.StatementExecutor
import com.kotera.port.core.sem.TestEvalContext
import com.kotera.port.core.sem.instr
import com.kotera.port.core.stmt.ExpressionArrayArgument
import com.kotera.port.core.stmt.FunctionCode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * M4-M `m-delchara`：DELCHARA 两条重载的分流 + 文案原文（ADR-005 引擎侧直修后口径）。
 *
 * ## 语义根（全部回读原文，逐条带行号）
 * - 选型判据：`FunctionIdentifier.cs:1344-1397`（ADDCHARA / ADDSPCHARA / DELCHARA 同一个类
 *   三个注册位 `:3943/:3944/:3947`，DELCHARA = `flagDel: true`；`:1352` 实参 = INT_ANY）。
 *   isDel 只求值收集（`:1371-1375`），删除前按实参个数二选一：
 *   `:1387-1390` `array.Length == 1` 走单参 `DelCharacter(array[0])`；
 *   `:1391-1394` 否则（含 0 个实参）走数组参 `DelCharacter(array)`。
 * - 单参：`VariableEvaluator.cs:1241-1249` —— `:1245`
 *   `CodeEE(format(OoRDelChara, charaNo.ToString()))` 带具体编号；
 *   `:1247` Dispose 后 `:1248` RemoveAt。
 * - 数组参：`VariableEvaluator.cs:1251-1273` —— 原版 `:1259` 的 format 实参写成
 *   `charaNoList.ToString()`（数组对象本身）⇒ 上屏固定串 `System.Int64[]`、编号丢失
 *   （B2）；且 `:1253-1273` 边校验边 Dispose、全过才 Remove ⇒ 第 k 个抛错时前 k 个
 *   已释放仍在表内（B3）。
 *   `:1262-1265` 按对象判重（`list.Contains(characterData)`，CharacterData 未覆写
 *   Equals ⇒ 引用相等），串 = `DuplicateDelChara` 带编号（`:1264` 传 `num.ToString()`）；
 *   `:1269-1272` 全部校验通过后才按实参顺序 `CharacterList.Remove(item)`。
 * - 文案原文（zhs）：`lang.emuera-zhs.xml:314` `试图删除不存在的注册角色({0})`、
 *   `:315` `相同的注册角色编号({0})被重复指定`（注册处 Lang.cs:1438 / :1442）。
 *
 * ## 本文件的断言口径
 * ADR-005 新口径（2026-11-17）= 引擎侧直修为真确语义，故：
 * - 两条重载的越界串都带具体编号且逐字一致（B2 不再复刻）；
 * - 数组参走两阶段（先全量校验、全过才摘除）⇒ 任何失败都零损坏（B3 不再复刻），
 *   用例断「抛后表原样 + 每族系统变量照常读写」，不再断半死态；
 * - 分流点仍在语句层（`ps.size == 1`），数组入口不自行转单参。
 */

class DelCharaOverloadTest {

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    private fun storeWith(vararg nos: Long): VariableStore {
        val s = VariableStore()
        nos.forEach { s.registerTemplate(CharacterTemplate(no = it, name = "角色$it", csvNo = it)) }
        nos.forEach { s.addCharacter(it) }
        return s
    }

    /** 余表的 NO 序列（删除次序等价性的观测量）。 */
    private fun noSequence(s: VariableStore): List<Long> =
        (0 until s.characters.count).map { s.readInt("NO", longArrayOf(it.toLong())) }

    private fun charaNum(s: VariableStore): Long = s.readInt("CHARANUM", longArrayOf())

    /** 只到语句层 DELCHARA 分支的最小语境（该分支文件本路由他路独占，此处只调用不修改）。 */
    private class StmtEnv(val store: VariableStore = VariableStore()) {
        private val console = FakeConsoleSink()
        private val eval = BuiltinEvalContext(TestEvalContext(store), store, BuiltinHost.DEFAULT)
        private val ctx = ExecContext(variables = store, eval = eval, console = console)
        private val executor = StatementExecutor()

        fun templateNos(vararg nos: Long): StmtEnv {
            nos.forEach { store.registerTemplate(CharacterTemplate(no = it, name = "角色$it", csvNo = it)) }
            return this
        }

        fun add(vararg nos: Long) { nos.forEach { store.addCharacter(it) } }

        fun del(vararg nos: Long) = executor.execute(instr(FunctionCode.DELCHARA, charaArg(*nos)), ctx)
    }

    // ------------------------------------------------------------------
    // 单元 1 · 单参重载：越界带编号（VariableEvaluator.cs:1241-1249）
    // ------------------------------------------------------------------

    /**
     * spec: `VariableEvaluator.cs:1243`（`charaNo < 0 || charaNo >= Count`）+ `:1245`
     * （format 实参 `charaNo.ToString()`）+ zhs 表形 `lang.emuera-zhs.xml:314`。
     * 角色数**不进串**（原版文案里没有 Count），旧实现的「（角色数 N）」尾巴是自造的。
     */
    @Test
    fun `单参越界 报具体编号的原文串`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacter(5) }
        assertEquals("试图删除不存在的注册角色(5)", e.message)
        assertEquals(3L, charaNum(s), "越界不改表（:1245 先于 :1247 抛）")
        assertEquals(listOf(10L, 20L, 30L), noSequence(s))
    }

    /**
     * 负编号同样入串：`:1243` 的 `charaNo < 0` 与 `:1245` 的 `charaNo.ToString()` 对
     * long 取原值 ⇒ -1 上屏 `-1`（不是 4294967295、也不是绝对值）。
     */
    @Test
    fun `单参越界 负编号原样入串`() {
        val s = storeWith(10)
        val e = assertFailsWith<CodeEE> { s.deleteCharacter(-1) }
        assertEquals("试图删除不存在的注册角色(-1)", e.message)
        assertEquals(1L, charaNum(s))
    }

    // ------------------------------------------------------------------
    // 单元 2 · 数组参重载：越界报具体编号 + 零损坏（ADR-005 直修）
    // ------------------------------------------------------------------

    /**
     * **ADR-005 直修（B2）**：`VariableEvaluator.cs:1259` 原版把 format 实参写成
     * `charaNoList.ToString()`（数组对象本身），CLR 对数组只给类型全名 ⇒ 编号丢失。
     * 本侧与单参 `:1245` 对齐，上屏 `试图删除不存在的注册角色(5)`（半角括号、十进制）。
     * 同时（B3）两阶段校验先抛 ⇒ 表零损坏（CHARANUM 与 NO 序列原样）。
     */
    @Test
    fun `数组参越界 报具体编号的原文串`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(0, 5)) }
        assertEquals("试图删除不存在的注册角色(5)", e.message)
        assertTrue(e.message!!.contains("(5)"), "半角括号 + 十进制编号")
        assertNotEquals("试图删除不存在的注册角色(System.Int64[])", e.message, "不得再出现数组类型全名")
        assertEquals(3L, charaNum(s), "校验相位抛在摘除前 ⇒ 表不动")
        assertEquals(listOf(10L, 20L, 30L), noSequence(s))
    }

    /**
     * 越界编号随出错元素变化（按实参顺序取第一条失败）：`9 0` 报 9、`0 7` 报 7。
     */
    @Test
    fun `数组参越界编号随出错元素变化`() {
        val s = storeWith(10, 20, 30)
        val first = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(9, 0)) }
        val later = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(0, 7)) }
        assertEquals("试图删除不存在的注册角色(9)", first.message)
        assertEquals("试图删除不存在的注册角色(7)", later.message)
    }

    /** 单参与数组参越界串逐字一致；负编号同样原样入串。 */
    @Test
    fun `单参与数组参越界文案逐字一致`() {
        val s = storeWith(10, 20, 30)
        val single = assertFailsWith<CodeEE> { s.deleteCharacter(5) }
        val array = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(0, 5)) }
        assertEquals("试图删除不存在的注册角色(5)", single.message)
        assertEquals(single.message, array.message)
        val neg = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(-1)) }
        assertEquals("试图删除不存在的注册角色(-1)", neg.message, "long 原值入串")
    }

    // ------------------------------------------------------------------
    // 单元 3 · 语句层按实参个数分流（FunctionIdentifier.cs:1385-1395）
    // ------------------------------------------------------------------

    /**
     * 语句层读数：`DELCHARA 5`、`DELCHARA 0 5` 都报 `(5)`；三实参 `DELCHARA 0 1 9` 报第
     * 一条越界 `(9)`。分流仍按实参个数，点已按原版上移到 `core/sem/StatementExecutor.kt`
     * 的 DELCHARA 分支（`if (ps.size == 1)`）。
     */
    @Test
    fun `语句层按实参个数分流 两条路径同文案`() {
        val env = StmtEnv().templateNos(10, 20, 30)
        env.add(10, 20, 30)
        val single = assertFailsWith<CodeEE> { env.del(5) }
        assertEquals("试图删除不存在的注册角色(5)", single.message)
        val pair = assertFailsWith<CodeEE> { env.del(0, 5) }
        assertEquals("试图删除不存在的注册角色(5)", pair.message)
        assertEquals(3L, charaNum(env.store), "两次越界都不改表")
        val triple = assertFailsWith<CodeEE> { env.del(0, 1, 9) }
        assertEquals("试图删除不存在的注册角色(9)", triple.message, "按实参顺序取首条越界")
    }

    /**
     * 分流**只在语句层**：直接调数组入口时，1 个元素的数组也走数组参路径，不内部转单参；
     * 单元素合法时照常删该行（数组入口语义不变）。
     */
    @Test
    fun `数组入口单元素数组按数组语义处理`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(5)) }
        assertEquals("试图删除不存在的注册角色(5)", e.message)
        assertEquals(3L, charaNum(s))
        s.deleteCharacters(longArrayOf(2))
        assertEquals(listOf(10L, 20L), noSequence(s), "单元素数组 = 正常删一行")
        assertEquals(2L, charaNum(s))
    }

    /** 零实参：`array.Length == 0` ⇒ `:1391-1394` 数组入口，`:1254` 循环零次 ⇒ 整体 no-op。 */
    @Test
    fun `语句层零实参走数组入口整体无操作`() {
        val env = StmtEnv().templateNos(10, 20)
        env.add(10, 20)
        env.del()
        assertEquals(2L, charaNum(env.store))
        assertEquals(listOf(10L, 20L), noSequence(env.store))
    }

    // ------------------------------------------------------------------
    // 单元 4 · 重复指定（VariableEvaluator.cs:1262-1265）
    // ------------------------------------------------------------------

    /**
     * 判重串 = `DuplicateDelChara`（zhs `lang.emuera-zhs.xml:315`），`:1264` 的 format
     * 实参是 `num.ToString()` ⇒ **这条原版没写坏，带编号**（与 :1259 的越界串相对照）。
     * 判重相位在越界判定**之后**（`:1257` 早于 `:1262`）且按实参顺序逐个判：
     * `0 1 0` 的第三个元素才撞上重复。
     */
    @Test
    fun `数组参重复指定 报编号的原文串`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(0, 1, 0)) }
        assertEquals("相同的注册角色编号(0)被重复指定", e.message)
        assertEquals(3L, charaNum(s), "抛在 :1264，Remove 循环 :1269 不可达")
        assertEquals(listOf(10L, 20L, 30L), noSequence(s))
    }

    /**
     * 同一元素上**越界优先于判重**（`:1257` 在 `:1262` 之前）：`9 9` 撞的是越界分支
     * （编号 9 越界），不是重复分支 ⇒ 上屏 `试图删除不存在的注册角色(9)`，零损坏。
     */
    @Test
    fun `数组参同位置既越界又重复时越界分支优先`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(9, 9)) }
        assertEquals("试图删除不存在的注册角色(9)", e.message)
        assertEquals(3L, charaNum(s))
    }

    // ------------------------------------------------------------------
    // 单元 5 · 成功路径的顺序读数与次序等价性
    // ------------------------------------------------------------------

    /**
     * 正常删除后的顺序读数：摘掉 {1,3} 后余表必为 `10 20 50`（左移保序）。
     * 原版 `:1269-1272` 按**实参顺序**逐个 `Remove(item)`，移植侧
     * `VariableStore.deleteCharacters` 按**位置降序** removeAt；两者摘除的是同一组互异
     * 元素 ⇒ 余下的相对顺序与摘除次序无关（CharacterTable.removeAt 只做区间左移）。
     * 本用例把两种实参顺序钉成同一读数，就是这个等价性的观测量。
     */
    @Test
    fun `数组参正常删除后余表顺序与实参顺序无关`() {
        val a = storeWith(10, 20, 30, 40, 50)
        a.deleteCharacters(longArrayOf(3, 1))
        assertEquals(listOf(10L, 30L, 50L), noSequence(a))
        assertEquals(3L, charaNum(a))

        val b = storeWith(10, 20, 30, 40, 50)
        b.deleteCharacters(longArrayOf(1, 3))
        assertEquals(noSequence(a), noSequence(b), "摘除次序不改变余表（成功路径两侧等价）")
    }

    /**
     * 单参重载的余表读数（`:1248` RemoveAt 左移）+ 删除末尾元素的边界。
     */
    @Test
    fun `单参正常删除左移读数`() {
        val s = storeWith(10, 20, 30)
        s.deleteCharacter(1)
        assertEquals(listOf(10L, 30L), noSequence(s))
        s.deleteCharacter(1)
        assertEquals(listOf(10L), noSequence(s))
        assertEquals("试图删除不存在的注册角色(1)", assertFailsWith<CodeEE> { s.deleteCharacter(1) }.message)
    }

    /**
     * 越界判据取的是**删除前**的 Count（`:1257` 在循环内、`Remove` 在 `:1269` 之后）：
     * 4 只角色删 `{1,2,3}` 时，位置 3 仍按 Count=4 判定合法。若改成「边校验边删」
     * （count 递减）这里会误报越界 ⇒ 本用例钉住校验期不改表。
     */
    @Test
    fun `数组参校验期不缩表 位置按删除前的角色数判定`() {
        val s = storeWith(10, 20, 30, 40)
        s.deleteCharacters(longArrayOf(3, 2, 1))
        assertEquals(listOf(10L), noSequence(s))
        assertEquals(1L, charaNum(s))
    }

    /** 零实参形态：`:1387-1394` 走数组参重载，`:1254` 循环零次、`:1269` 空转 ⇒ 整体 no-op。 */
    @Test
    fun `数组参空数组整体无操作`() {
        val s = storeWith(10, 20)
        s.deleteCharacters(longArrayOf())
        assertEquals(listOf(10L, 20L), noSequence(s))
        assertEquals(2L, charaNum(s))
    }

    // ------------------------------------------------------------------
    // 单元 6 · 失败路径零损坏（ADR-005 直修后：半死态从根上不可能再生）
    // ------------------------------------------------------------------

    /**
     * **a) 数组参越界零损坏**：`DELCHARA 0 5`（表内 3 个）在 `:1259` 越界分支抛
     * `试图删除不存在的注册角色(5)`；两阶段实现先全量校验再摘除，故抛后：
     * - CHARANUM 与 NO 序列原样（没有行被摘走）；
     * - 0/1/2 号角色的系统 1 维（BASE）、2 维（CDFLAG）、1 维字符串（CSTR）与
     *   0 维（NO/NAME）**全部可正常读写** —— 这是零损坏正向断言，取代旧「半死态」用例。
     * 原版此形态会把前若干行 Dispose 后留在表内（B3），本侧删除半死机制后该形态不可达。
     */
    @Test
    fun `数组参越界零损坏 抛后各族系统变量照常读写`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(0, 5)) }
        assertEquals("试图删除不存在的注册角色(5)", e.message)
        assertEquals(3L, charaNum(s))
        assertEquals(listOf(10L, 20L, 30L), noSequence(s))
        for (i in 0L..2L) {
            assertEquals("角色${10 + i * 10}", s.readStr("NAME", longArrayOf(i)))
            assertTrue(s.readInt("NO", longArrayOf(i)) > 0L)
            s.writeInt("BASE", longArrayOf(i, 0), i + 1)
            assertEquals(i + 1, s.readInt("BASE", longArrayOf(i, 0)))
            s.writeInt("CDFLAG", longArrayOf(i, 0, 0), 1)
            assertEquals(1L, s.readInt("CDFLAG", longArrayOf(i, 0, 0)))
            s.writeStr("CSTR", longArrayOf(i, 0), "c$i")
            assertEquals("c$i", s.readStr("CSTR", longArrayOf(i, 0)))
        }
        s.setAll("CFLAG", 7, charaPos = 1)
        assertEquals(7L, s.readInt("CFLAG", longArrayOf(1, 0)), "VARSET 整段写不再踩闸")
        assertEquals(3L, charaNum(s), "后续成功路径照旧")
    }

    /**
     * **c) 重复编号零损坏**：`DELCHARA 1 1` 在 `:1264` 重复分支抛
     * `相同的注册角色编号(1)被重复指定`；校验相位抛在摘除前 ⇒ 表原样、1 号行照常读写。
     */
    @Test
    fun `数组参重复编号零损坏 表原样`() {
        val s = storeWith(10, 20, 30)
        val e = assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(1, 1)) }
        assertEquals("相同的注册角色编号(1)被重复指定", e.message)
        assertEquals(3L, charaNum(s))
        assertEquals(listOf(10L, 20L, 30L), noSequence(s))
        s.writeInt("BASE", longArrayOf(1, 0), 42)
        assertEquals(42L, s.readInt("BASE", longArrayOf(1, 0)))
    }





    /**
     * **d) 成功路径**：`DELCHARA 0 2`（3 个角色）后，左移正确（余行 NO = 20）、
     * `CHARANUM` = 1；槽位删除回调按**从大到小的摘除序**逐行上报（先 2 后 0），
     * 且每次回调时表内行数已减（`:1269-1272` 先 Remove 再继续 ⇒ 回调读数 2、1）。
     */
    @Test
    fun `数组参成功路径 左移正确且回调逐行上报`() {
        val rec = RowDeleteRecorder()
        val s = VariableStore(charaSlotProjector = rec)
        listOf(10L, 20L, 30L).forEach { s.registerTemplate(CharacterTemplate(no = it, name = "角色$it", csvNo = it)) }
        listOf(10L, 20L, 30L).forEach { s.addCharacter(it) }
        rec.countProvider = { s.characters.count }
        s.deleteCharacters(longArrayOf(0, 2))
        assertEquals(1L, charaNum(s))
        assertEquals(listOf(20L), noSequence(s), "余行左移正确")
        assertEquals(listOf(2, 0), rec.deleted, "从大到小摘除，逐次回调")
        assertEquals(listOf(2, 1), rec.countsAtDelete, "回调时该行已摘走")
        s.writeInt("BASE", longArrayOf(0, 0), 9)
        assertEquals(9L, s.readInt("BASE", longArrayOf(0, 0)), "余行照常读写")
    }



    /**
     * 判重依据的口径差（`:1262-1265` 按**对象**、移植侧按**位置**）：
     * 原版 CharacterList 的每个元素都由 `new CharacterData(...)` 产生
     * （`:1209/:1220/:1231/:1238/:2315` 配合 `:2310` 的 new、`:2449/:2634`；
     * `COPYCHARA` 只是 `CopyTo` 值拷贝 `:1366`，不把实例搬进表），
     * CharacterData 又没覆写 Equals ⇒ 可达状态里「按对象判重」与「按位置判重」同解。
     * 本用例钉的就是这个同解读数；若日后出现别名角色（同实例多位置），本用例不够、
     * 需按 :1262 改成对象判重 ⇒ TODO(verify)（卡点：SoA 角色表表达不了实例别名）。
     */
    @Test
    fun `数组参重复位置判重读数与原版对象判重一致`() {
        val s = storeWith(10, 20, 30)
        assertEquals(
            "相同的注册角色编号(2)被重复指定",
            assertFailsWith<CodeEE> { s.deleteCharacters(longArrayOf(2, 0, 2)) }.message,
        )
        // 位置互异但值域合法：原版不会因「对象判重」误报（列表里没有别名）
        s.deleteCharacters(longArrayOf(2, 0, 1))
        assertEquals(0L, charaNum(s))
    }
}

/**
 * DELCHARA 的 INT_ANY 实参形态（`FunctionIdentifier.cs:1352` 的 ArgumentParser 选型；
 * 移植侧入参形状同 `core/sem/StatementExecutor.kt:599-601`）。
 * 文件私有，与 `core/stmt/StmtFamilyAuditTest.kt`、`core/fn/IsaGapTest.kt` 的同名
 * 文件私有辅助互不冲突。
 */
private fun charaArg(vararg nos: Long) =
    ExpressionArrayArgument(nos.map { IntLiteral(it) as Expr? })
/**
 * 槽位删除回调的记账桩：[deleted] 记行号、[countsAtDelete] 记回调时刻的表内行数；
 * 其余成员只给最小实现（本用例不驱动投射/退场路径）。
 */
private class RowDeleteRecorder : ICharaSlotProjector {
    val deleted = mutableListOf<Int>()
    val countsAtDelete = mutableListOf<Int>()
    var countProvider: () -> Int = { 0 }

    override fun project(entityId: Long): Int = -1

    override fun unproject(entityId: Long): Boolean = false

    override fun charIndexOf(entityId: Long): Int = -1

    override val rosterGeneration: Long get() = 0L

    override fun charIndexOfChecked(entityId: Long, expectedGeneration: Long): Int = -1

    override fun entityAt(charIndex: Int): Long = EntityIdCodec.NULL

    override fun projectedEntities(): LongArray = LongArray(0)

    override fun syncFromCharaSlot(entityId: Long) = Unit

    override fun onCharacterRowsPermuted(permutation: IntArray) = Unit

    override fun onCharacterRowDeleted(charIndex: Int) {
        deleted += charIndex
        countsAtDelete += countProvider()
    }

    override fun onWorldReset() = Unit
}

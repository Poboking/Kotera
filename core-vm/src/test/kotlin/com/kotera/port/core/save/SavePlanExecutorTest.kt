package com.kotera.port.core.save

import com.kotera.port.core.save.SaveRecovery.CommitState
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import com.kotera.port.core.save.SaveTransactionFixture as F

/**
 * SavePlanExecutor 契约闸（§8；RecoveryPlan 的动作半边）。
 *
 * 钉住：三条非 Halt 计划的磁盘终局、Halt 零 I/O、RollForward 先换名后写 COMMITTED、
 * RollBack 先删 `.part`、`.bak` 活到 journal 删除之后、执行器自身中途崩溃后重入仍按
 * 原判定收敛，以及「读 journal → plan → 执行」端到端。
 */
class SavePlanExecutorTest {

    private fun planFor(io: FakeTransactionIo, journal: SaveRecovery.Journal) =
        SaveRecovery.plan(journal, F.observeFromDisk(io, journal))

    @Test
    fun `KeepOld_旧档原样_残件与journal清除`() {
        val io = F.seededIo()
        io.disk[F.SAV_PART] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = F.RT2_NEW.copyOf()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.PREPARED, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)
        assertIs<SaveRecovery.RecoveryPlan.KeepOld>(plan)

        assertEquals(SavePlanExecutor.ExecutionResult.KeptOld, SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan))
        assertEquals(F.SAV_OLD.asList(), io.disk[F.SAV_TARGET]!!.asList())
        assertEquals(F.RT2_OLD.asList(), io.disk[F.RT2_TARGET]!!.asList())
        assertTrue(io.disk[F.SAV_PART] == null)
        assertTrue(io.disk[F.RT2_PART] == null)
        assertTrue(io.disk[F.SAV_BAK] == null)
        assertTrue(io.disk[F.RT2_BAK] == null)
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
    }

    @Test
    fun `RollForward_剩余换名_先换名后补写COMMITTED再清理`() {
        val io = F.seededIo()
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = F.RT2_NEW.copyOf()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.BACKED_UP, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)
        assertIs<SaveRecovery.RecoveryPlan.RollForward>(plan)
        io.ops.clear()

        val result = SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledForward(1), result)
        assertEquals(sha256Hex(F.SAV_NEW), sha256Hex(io.disk[F.SAV_TARGET]!!))
        assertEquals(sha256Hex(F.RT2_NEW), sha256Hex(io.disk[F.RT2_TARGET]!!))
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
        val renameAt = io.ops.indexOf("RENAME:${F.RT2_PART}->${F.RT2_TARGET}")
        val commitAt = io.ops.indexOf("WRITE:${F.JOURNAL_PATH}")
        assertTrue(renameAt >= 0 && commitAt > renameAt, "换名必须先于 COMMITTED 写入: ${io.ops}")
    }

    @Test
    fun `RollForward_COMMITTED已写不重复写journal`() {
        val io = F.seededIo()
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_TARGET] = F.RT2_NEW.copyOf()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.COMMITTED, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)
        assertIs<SaveRecovery.RecoveryPlan.RollForward>(plan)
        io.ops.clear()

        val result = SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledForward(0), result)
        assertTrue(io.ops.none { it == "WRITE:${F.JOURNAL_PATH}" })
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
    }

    @Test
    fun `RollForward_写完COMMITTED即断电_重入只清理`() {
        val io = F.seededIo()
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = F.RT2_NEW.copyOf()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.BACKED_UP, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)

        // 清理面 4 次删除后、journal 删除前断电 ⇒ 盘上应留下 COMMITTED journal。
        io.crashPoint = CrashPoint(OpKind.DELETE, 5)
        assertThrows<SimulatedCrash> { SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan) }
        assertEquals(CommitState.COMMITTED, SaveTransaction(io, F.JOURNAL_PATH).readJournal()!!.commitState)

        io.crashPoint = null
        val result = SavePlanExecutor.recoverAndExecute(io, F.JOURNAL_PATH)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledForward(0), result)
        assertEquals(sha256Hex(F.RT2_NEW), sha256Hex(io.disk[F.RT2_TARGET]!!))
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
    }

    @Test
    fun `RollBack_整对回滚_先删part且bak活到journal之后`() {
        val io = F.seededIo()
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = "corrupt".toByteArray()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.BACKED_UP, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)
        assertIs<SaveRecovery.RecoveryPlan.RollBack>(plan)
        io.ops.clear()

        val result = SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledBack(2), result)
        assertEquals(F.SAV_OLD.asList(), io.disk[F.SAV_TARGET]!!.asList())
        assertEquals(F.RT2_OLD.asList(), io.disk[F.RT2_TARGET]!!.asList())
        assertTrue(io.disk[F.SAV_PART] == null)
        assertTrue(io.disk[F.RT2_PART] == null)
        assertTrue(io.disk[F.SAV_BAK] == null)
        assertTrue(io.disk[F.RT2_BAK] == null)
        assertTrue(io.disk[F.JOURNAL_PATH] == null)

        val partDeleteAt = io.ops.indexOf("DELETE:${F.RT2_PART}")
        val firstRestoreAt = io.ops.indexOf("WRITE:${F.SAV_TARGET}")
        val journalDeleteAt = io.ops.indexOf("DELETE:${F.JOURNAL_PATH}")
        val bakDeleteAt = io.ops.indexOf("DELETE:${F.SAV_BAK}")
        assertTrue(partDeleteAt in 0 until firstRestoreAt, ".part 必须先于恢复删除: ${io.ops}")
        assertTrue(journalDeleteAt in 0 until bakDeleteAt, "journal 必须先于 .bak 删除: ${io.ops}")
    }

    @Test
    fun `RollBack执行中途断电_重入仍整对回滚`() {
        val io = F.seededIo()
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = "corrupt".toByteArray()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.BACKED_UP, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)

        io.crashPoint = CrashPoint(OpKind.FSYNC, 1)
        assertThrows<SimulatedCrash> { SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan) }
        assertTrue(io.disk[F.SAV_PART] == null && io.disk[F.RT2_PART] == null)
        assertTrue(io.disk[F.SAV_BAK] != null && io.disk[F.RT2_BAK] != null)
        assertTrue(io.disk[F.JOURNAL_PATH] != null)

        io.crashPoint = null
        val result = SavePlanExecutor.recoverAndExecute(io, F.JOURNAL_PATH)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledBack(2), result)
        assertEquals(F.SAV_OLD.asList(), io.disk[F.SAV_TARGET]!!.asList())
        assertEquals(F.RT2_OLD.asList(), io.disk[F.RT2_TARGET]!!.asList())
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
    }

    @Test
    fun `RollBack目标静默半截写_必须fail-closed且保留journal与bak_重入自愈`() {
        // 生产写面 NioSaveTransactionIo.write 是单次 channel.write（NioSaveTransactionIo.kt:53），
        // 没有同仓 RootedSaveFileIo 的「write 可能部分写入，必须循环到缓冲耗尽」循环
        // （SaveFileIo.kt:262）：静默半截写不抛异常。回滚写路若不回读校验，半截目标会
        // 随 journal 与 .bak 的删除变成永久损坏且无恢复源 —— 本闸钉住「写后按
        // journal.oldSha256 回读，不符即抛、恢复源保留」。
        val io = F.seededIo()
        val shortWrite = ShortWriteTargetIo(io, F.SAV_TARGET)
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = "corrupt".toByteArray()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        io.disk[F.RT2_BAK] = F.RT2_OLD.copyOf()
        val journal = F.journal(CommitState.BACKED_UP, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)
        assertIs<SaveRecovery.RecoveryPlan.RollBack>(plan)

        // sav 目标写入静默半截：未修复时回滚会「成功」，journal 与 .bak 随后全删。
        assertThrows<IllegalStateException> {
            SavePlanExecutor(shortWrite, F.JOURNAL_PATH).execute(journal, plan)
        }
        // 恢复源必须原样保留：journal 未删、.bak 对未删，下一次恢复可按同一判定重做。
        assertTrue(io.disk[F.JOURNAL_PATH] != null)
        assertTrue(io.disk[F.SAV_BAK] != null && io.disk[F.RT2_BAK] != null)

        // 重入（写入面恢复健康）：按同一判定整对回滚收敛，残件清光。
        shortWrite.shortWriteEnabled = false
        val result = SavePlanExecutor.recoverAndExecute(shortWrite, F.JOURNAL_PATH)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledBack(2), result)
        assertEquals(F.SAV_OLD.asList(), io.disk[F.SAV_TARGET]!!.asList())
        assertEquals(F.RT2_OLD.asList(), io.disk[F.RT2_TARGET]!!.asList())
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
        assertTrue(io.disk[F.SAV_BAK] == null && io.disk[F.RT2_BAK] == null)
    }

    @Test
    fun `Halt_零动作原样报告`() {
        val io = F.seededIo()
        io.disk[F.SAV_TARGET] = F.SAV_NEW.copyOf()
        io.disk[F.RT2_PART] = "corrupt".toByteArray()
        io.disk[F.SAV_BAK] = F.SAV_OLD.copyOf()
        val journal = F.journal(CommitState.BACKED_UP, F.savMember(), F.rt2Member())
        F.writeJournalToDisk(io, journal)
        val plan = planFor(io, journal)
        assertIs<SaveRecovery.RecoveryPlan.Halt>(plan)
        val before = io.disk.mapValues { it.value.copyOf() }
        io.ops.clear()

        val result = SavePlanExecutor(io, F.JOURNAL_PATH).execute(journal, plan)
        assertIs<SavePlanExecutor.ExecutionResult.Halted>(result)
        assertTrue(io.ops.isEmpty(), "Halt 不得有任何 I/O: ${io.ops}")
        assertEquals(before.keys, io.disk.keys)
        for ((path, bytes) in before) assertTrue(bytes.contentEquals(io.disk[path]))
    }

    @Test
    fun `无journal不进入恢复`() {
        val io = F.seededIo()
        val result = SavePlanExecutor.recoverAndExecute(io, F.JOURNAL_PATH)
        assertEquals(SavePlanExecutor.ExecutionResult.NoJournal, result)
        assertEquals(F.SAV_OLD.asList(), io.disk[F.SAV_TARGET]!!.asList())
        assertEquals(F.RT2_OLD.asList(), io.disk[F.RT2_TARGET]!!.asList())
    }

    @Test
    fun `真实写入断电_向前补完端到端`() {
        val (io, _) = F.crashedExecute(CrashPoint(OpKind.RENAME, 2))
        // 换名 #2 前断电 ⇒ sav 已替换、rt2 仍以 .part 待换名。
        assertNotEquals(sha256Hex(F.RT2_NEW), sha256Hex(io.disk[F.RT2_TARGET] ?: ByteArray(0)))

        val result = SavePlanExecutor.recoverAndExecute(io, F.JOURNAL_PATH)
        assertEquals(SavePlanExecutor.ExecutionResult.RolledForward(1), result)
        assertEquals(sha256Hex(F.SAV_NEW), sha256Hex(io.disk[F.SAV_TARGET]!!))
        assertEquals(sha256Hex(F.RT2_NEW), sha256Hex(io.disk[F.RT2_TARGET]!!))
        assertTrue(io.disk[F.JOURNAL_PATH] == null)
    }

    /**
     * 只对 [targetPath] 静默半截写的假体：模拟阻塞 FileChannel 单次 write 少写不抛
     * （对照 RootedSaveFileIo 的同判据锚 SaveFileIo.kt:262「write 可能部分写入，
     * 必须循环到缓冲耗尽」；NioSaveTransactionIo.write 无该循环）。
     */
    private class ShortWriteTargetIo(
        private val inner: FakeTransactionIo,
        private val targetPath: String,
    ) : SaveTransactionIo {
        var shortWriteEnabled = true

        override fun read(path: String): ByteArray? = inner.read(path)

        override fun write(path: String, bytes: ByteArray) {
            if (shortWriteEnabled && path == targetPath && bytes.size > 1) {
                inner.write(path, bytes.copyOfRange(0, bytes.size / 2))
            } else {
                inner.write(path, bytes)
            }
        }

        override fun fsync(path: String) = inner.fsync(path)

        override fun rename(from: String, to: String) = inner.rename(from, to)

        override fun delete(path: String) = inner.delete(path)

        override fun availableBytes(): Long = inner.availableBytes()
    }
}

package com.kotera.port.core.host.async

import com.kotera.port.core.host.ConsoleSink
import com.kotera.port.core.vars.VariableStore

/**
 * **唯一**允许跨越线程边界的结果形态（ASYNC-PLAN I2）。
 *
 * 工作线程只负责把「要发生什么」封装成一个 [VmCommand]，不允许直接读写 [VariableStore]、
 * 不允许直接打印（ASYNC-PLAN I1）。应用时机由 VM 线程在**语句边界**决定，顺序 = 入队顺序。
 *
 * 为什么是 lambda 而不是 sealed 指令集：命令体本来就是"在 VM 线程上跑一段正常代码"，
 * 把它拆成有限指令集只会让每个调用点都写一遍解包。确定性由**顺序 + 代际**保证，不是由
 * 指令集的封闭性保证。
 */
fun interface VmCommand {
    fun apply(ctx: VmApplyContext)
}

/** 命令执行面：只暴露 VM 线程上合法的东西。 */
interface VmApplyContext {
    val console: ConsoleSink
    val store: VariableStore

    /** 应用这一刻的会话代际；命令可据此再确认一次"我还是当前这一局"。 */
    val generation: Long
}

/**
 * 命令邮箱入口。
 *
 * `post` **永不阻塞**：队列满/已关闭就返回 false，调用方丢弃结果（ASYNC-PLAN §7「工作线程
 * 永不等待 VM」是死锁免疫的根）。背压表现在生产者侧，不表现在锁上。
 */
interface VmCommandSink {
    fun post(cmd: VmCommand, generation: Long): Boolean
}

/** 缺省实现：headless / 单测 / 未接异步时的空转面。 */
object NoopVmCommandSink : VmCommandSink {
    override fun post(cmd: VmCommand, generation: Long): Boolean = false
}

package com.kotera.port.vmdbg

import com.kotera.port.kernel.KernelOracleCapture
import java.io.PrintStream

/**
 * M0 golden capture entry for the Rust kernel (CONTRACT-RUST-KERNEL §4.2).
 *
 * The capture implementation lives in `:core-vm-testkit`
 * (`com.kotera.port.kernel.KernelOracleCapture`). `:tools:vmdbg` declares an
 * `implementation(project(":core-vm-testkit"))` dependency so `installDist`
 * ships the testkit jar and this command runs directly from Gradle output.
 *
 * Usage: `vmdbg kernel-oracle --fixture <file.erb|dir> --out <dir> [--entry MAIN]`.
 * Exit codes follow vmdbg: 0 = capture written, 1 = usage/assembly error,
 * 2 = fixture (target) missing.
 */
object CmdKernelOracle {
    @JvmStatic
    fun run(parsed: Args, out: PrintStream, err: PrintStream): Int {
        val fixture = parsed.value("--fixture")
        val outDir = parsed.value("--out")
        if (fixture == null || outDir == null) {
            err.println("用法: vmdbg kernel-oracle --fixture <file.erb|目录> --out <目录> [--entry MAIN]")
            return 1
        }
        val entry = parsed.value("--entry") ?: "MAIN"
        return try {
            KernelOracleCapture.run(
                arrayOf("--fixture", fixture, "--out", outDir, "--entry", entry),
                out,
                err,
            )
        } catch (e: Exception) {
            err.println("vmdbg: kernel-oracle 失败: ${e.javaClass.simpleName}: ${e.message}")
            1
        }
    }
}

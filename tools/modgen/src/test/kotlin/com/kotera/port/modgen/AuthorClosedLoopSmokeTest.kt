package com.kotera.port.modgen

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 「作者从零到玩家可装」的真闭环烟测（第一段：出包面）。
 *
 * 链路（每一环都走真实实现，不自搭等价物）：
 * 1. `NewModScaffold.runCli`（`new-mod` 的真实实现，`ManifestBuild.kt:46-57` 的 CLI 分派落到它）；
 * 2. 作者动作：接生成器写 `src/generated`（`AccessorEmit`，与入库生成物同口径）、写一个 `.ERB` 源、
 *    往 `<PACKAGE_ID>.assets/` 放一张图；
 * 3. `ModCheck.runCli`（`check-mod` 真实实现）⇒ 0 error；
 * 4. `PackMod.runCli`（`pack-mod` 真实实现）出包两次 ⇒ 字节完全相同，且与冻结夹具
 *    [FIXTURE_BASE64] 逐字节相同（产物含打包器写的包级元数据 `kotera-pack.json`，它不计入
 *    摘要的「条目 N（源 X / 资源 Y）」，另有独立摘要行）；
 * 5. 反向：`PACKAGE_ID` 改成空白串（资源目录同步成 `.assets`，即 check-mod 文案要求作者做的
 *    「同步重命名」）⇒ `pack-mod` 退出码 1 拒包，消息点名条目 `.assets` 与判据「来源目录名」。
 *
 * ## 为什么「两段接力」而不是同进程 A/B
 *
 * 第二段（app 侧导入 + 运行期 `ModResourceStore` 读回）在 `:app` 测试源集，
 * `PackMod`/`PackModZip` 是 `internal object` 且 app 未依赖 `:tools:modgen`（`app/build.gradle.kts`
 * 无该依赖），本 lane 授权写面也不含 `tools/modgen/build.gradle.kts`，无法同进程真跑 pack-mod。
 * ⇒ 第一段本文件把真产物字节冻成 [FIXTURE_BASE64] 并断言行间一致，第二段
 * `app/src/test/kotlin/com/kotera/port/android/ModImportAuthorPackEndToEndTest.kt` 内嵌**同一份**
 * Base64 夹具做真导入 —— 两段由同一份字节钉住，模板/打包合同漂移会在两段各红一次。
 * 本文件不读任何别的测试的临时文件。
 *
 * ## 退出码怎么接
 *
 * `ManifestBuild.kt:46-57` 的 `main` 对三个子命令都是 `exitProcess(runCli(...))`，测试 JVM 内直调
 * `main` 会杀掉 Gradle test worker ⇒ 与既有 `PackModCliTest`/`ModCheckCliTest` 同口径，直调
 * `runCli(args, out, err)` 拿返回的 `Int` 当进程退出码断言（CLI 契约本体就在 `runCli` 里，
 * `main` 只剩把返回值交给 `exitProcess`）。
 */
class AuthorClosedLoopSmokeTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `作者闭环——new-mod→check-mod→pack-mod两次同字节且等于冻结夹具`() {
        // 1. new-mod 生成骨架（真实实现）。
        val module = tempDir.resolve("mod-mymod")
        val newMod = runNewMod(
            arrayOf("new-mod", "--package", TEST_PACKAGE_ID, "--name", "My", "--out", module.toString()),
        )
        assertEquals(0, newMod.exit, "new-mod 应成功：out=${newMod.out} err=${newMod.err}")
        assertScaffold(newMod.out, module)
        // 2. 作者动作：接生成器、写 ERB 源、往资源目录放一张图。
        authorContent(module)
        // 3. check-mod 真入口：生成物自己必须过自己的检查面。
        assertCheckModClean(module)
        // 4. pack-mod 连打两次 ⇒ 字节完全相同，且内容/字节符合合同。
        val zipA = outZip(tempDir, "out/a.zip")
        val zipB = outZip(tempDir, "out/b.zip")
        val packA = packOk(module, zipA)
        val packB = packOk(module, zipB)
        assertSameBytesTwice(packA, packB, zipA, zipB)
        assertPackContent(module, zipA)
        assertPackMeta(module, zipA)
        // 5. 冻结夹具：第二段 app 导入用同一份字节；漂移即红。
        assertFixture(Files.readAllBytes(zipA))
    }

    @Test
    fun `反向——坏PACKAGE_ID（空白串）pack-mod 拒包且点名条目与判据`() {
        val module = tempDir.resolve("mod-badid")
        val newMod = runNewMod(
            arrayOf("new-mod", "--package", TEST_PACKAGE_ID, "--name", "My", "--out", module.toString()),
        )
        assertEquals(0, newMod.exit, "new-mod 应成功：out=${newMod.out} err=${newMod.err}")
        authorContent(module)
        breakPackageIdentity(module)
        assertBadIdentityCaughtByCheckMod(module)
        assertBadIdentityRefusedByPackMod(module)
    }

    // ------------------------------------------------------------------
    // 闭环各环的断言（拆开是为了让每个函数都短于 detekt LongMethod 阈值）
    // ------------------------------------------------------------------

    /** new-mod 骨架面：计划行、五件套、以及「不带 ERB 源」这条作者约束。 */
    private fun assertScaffold(planOut: String, module: Path) {
        assertTrue(planOut.contains("PLAN: 7 个条目"), "new-mod 计划行：$planOut")
        assertTrue(Files.isRegularFile(declarationsFile(module)), "declarations 应生成")
        assertTrue(Files.isRegularFile(schemaFile(module)), "schema 应生成")
        assertTrue(Files.isRegularFile(module.resolve(TEST_ASSET_README)), "assets/README.txt 应生成")
        val fileNames = Files.walk(module).use { stream ->
            stream.filter { Files.isRegularFile(it) }.map { it.fileName.toString() }.toList()
        }
        assertTrue(
            fileNames.none { it.endsWith(".ERB") || it.endsWith(".ERH") },
            "骨架不应带 ERB 源（作者自己写）：$fileNames",
        )
    }

    /** 作者侧动作：接生成器、写 ERB 源、往 `<PACKAGE_ID>.assets/` 放一张图。 */
    private fun authorContent(module: Path) {
        writeGenerated(module)
        writeModuleFile(module, TEST_SOURCE, AUTHOR_ERB)
        val assetPath = module.resolve(TEST_ASSET_DIR).resolve(AUTHOR_ASSET_REL)
        Files.createDirectories(assetPath.parent)
        Files.write(assetPath, AUTHOR_ASSET)
    }

    /** check-mod 真入口：0 error 且汇总行可读。 */
    private fun assertCheckModClean(module: Path) {
        val check = runCheckCli(module.toString())
        assertEquals(0, check.exit, "check-mod 应 0 error：out=${check.out} err=${check.err}")
        assertTrue(check.out.contains("check-mod: 0 error(s)"), "check-mod 汇总行：${check.out}")
    }

    /** pack-mod 连打两次（不同 `--out`）⇒ 字节完全相同（确定性合同）。 */
    private fun assertSameBytesTwice(packA: PackRun, packB: PackRun, zipA: Path, zipB: Path) {
        assertTrue(packA.out.contains("pack-mod: 条目 3（源 1 / 资源 2）"), "条目计数：${packA.out}")
        assertTrue(
            packA.out.contains(
                "pack-mod: 元数据 $PACK_META_ENTRY_NAME" +
                    "（packageId=$TEST_PACKAGE_ID / version=$SCAFFOLD_VERSION）",
            ),
            "包元数据摘要行：${packA.out}",
        )
        assertContentEquals(Files.readAllBytes(zipA), Files.readAllBytes(zipB), "同输入两次打包字节必须完全相同")
        assertEquals(sha256Of(packA), sha256Of(packB), "两次 sha256 摘要行应一致")
    }

    /** 内容面：源与资源的路径/字节按 pack-mod 合同落进 zip。 */
    private fun assertPackContent(module: Path, zip: Path) {
        assertEquals(
            listOf(PACK_META_ENTRY_NAME, TEST_ASSET_README, AUTHOR_ASSET_ENTRY, TEST_SOURCE),
            entryNames(zip),
            "条目按路径字典序（元数据条目在 zip 根，排最前）",
        )
        assertContentEquals(AUTHOR_ERB.toByteArray(Charsets.UTF_8), entryBytes(zip, TEST_SOURCE), "ERB 源原样")
        assertContentEquals(AUTHOR_ASSET, entryBytes(zip, AUTHOR_ASSET_ENTRY), "作者资源原字节")
        val readme = entryBytes(zip, TEST_ASSET_README)
        assertContentEquals(
            Files.readAllBytes(module.resolve(TEST_ASSET_README)),
            readme,
            "骨架资源字节与落盘一致",
        )
        assertTrue(
            String(readme, Charsets.UTF_8).contains("日志面（context.logger"),
            "骨架 README 应含 CE 补的「日志面」一节（别把 CE 的模板正文改回去）",
        )
    }

    /**
     * 包级元数据面：条目内容必须与骨架自述身份一致（schema 所有权版本 / packageId / version）。
     *
     * 期望值不从生产实现（`PackModMeta.json`）取，而是从**生成物源码**取 version、用字面量钉住
     * JSON 键序与 schema —— 生产实现与测试互证而不是自证。
     */
    private fun assertPackMeta(module: Path, zip: Path) {
        val declarations = Files.readString(declarationsFile(module))
        assertTrue(
            declarations.contains("const val VERSION: String = \"$SCAFFOLD_VERSION\""),
            "骨架自述版本应为 $SCAFFOLD_VERSION：$declarations",
        )
        assertTrue(declarations.contains("version = VERSION"), "manifest 应引用 VERSION：$declarations")
        val expected = "{\"schema\":1,\"packageId\":\"$TEST_PACKAGE_ID\",\"version\":\"$SCAFFOLD_VERSION\"}"
        assertContentEquals(
            expected.toByteArray(Charsets.UTF_8),
            entryBytes(zip, PACK_META_ENTRY_NAME),
            "元数据条目内容（固定键序 / 无空白 / UTF-8）",
        )
    }

    /** 冻结夹具：第二段 app 导入用同一份字节；带刷新旋钮时改走自刷新（见 [FIXTURE_BASE64] KDoc）。 */
    private fun assertFixture(bytes: ByteArray) {
        if (refreshRequested()) {
            refreshPackFixtureSources(bytes)
            return
        }
        if (FIXTURE_BASE64.isNotEmpty()) {
            // 夹具按平台重钉时需要在失败现场拿到真产物字节（见 FIXTURE_BASE64 的 §刷新夹具）。
            assertEquals(
                zipContentDigest(fixtureZip()),
                zipContentDigest(bytes),
                FIXTURE_MISMATCH_HINT + "\nACTUAL_ZIP_B64=" + Base64.getEncoder().encodeToString(bytes),
            )
            return
        }
        val dump = repoRoot().resolve("build/author-loop-fresh.b64")
        Files.createDirectories(dump.parent)
        Files.write(dump, Base64.getEncoder().encode(bytes))
    }

    /** 坏状态：包身份改成空白串，资源目录同步成 `.assets`（check-mod 文案要求的同步重命名）。 */
    private fun breakPackageIdentity(module: Path) {
        replaceOnce(
            declarationsFile(module),
            "const val PACKAGE_ID: String = \"$TEST_PACKAGE_ID\"",
            "const val PACKAGE_ID: String = \"\"",
        )
        Files.move(module.resolve(TEST_ASSET_DIR), module.resolve(BAD_ASSET_DIR))
    }

    /** check-mod 面：空白前缀 ERROR 点名条目（`.assets`）与判据（来源目录名）。 */
    private fun assertBadIdentityCaughtByCheckMod(module: Path) {
        val check = runCheckCli(module.toString())
        assertEquals(1, check.exit, "check-mod 应报 1 error：out=${check.out} err=${check.err}")
        assertTrue(
            check.out.contains("资源目录前缀非法：$BAD_ASSET_DIR"),
            "应点名条目 $BAD_ASSET_DIR：${check.out}",
        )
        assertTrue(check.out.contains("来源目录名"), "应点名判据（来源目录名）：${check.out}")
    }

    /** pack-mod 面：真入口拒包（退出码 1），且不得留下半截 zip。 */
    private fun assertBadIdentityRefusedByPackMod(module: Path) {
        val zip = outZip(tempDir, "out/bad.zip")
        val pack = runPack(module.toString(), "--out", zip.toString())
        assertEquals(1, pack.exit, "坏 PACKAGE_ID 必须拒包：out=${pack.out} err=${pack.err}")
        assertTrue(
            pack.err.contains("pack-mod: 拒绝打包：check-mod 有 1 个 ERROR"),
            "stderr 拒包文案：${pack.err}",
        )
        assertTrue(
            pack.out.contains("pack-mod: check-mod 1 error(s), 0 warning(s)"),
            "汇总行：${pack.out}",
        )
        assertTrue(
            pack.out.contains("资源目录前缀非法：$BAD_ASSET_DIR"),
            "stdout 复述 findings：${pack.out}",
        )
        assertFalse(Files.exists(zip), "拒包不得写出 zip：$zip")
    }

    // ------------------------------------------------------------------
    // CLI 直调捕获（口径同 PackModTestSupport.runPack / ModCheckCliTest）
    // ------------------------------------------------------------------

    private fun runNewMod(args: Array<String>): PackRun {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = PrintStream(out, true, "UTF-8").use { outStream ->
            PrintStream(err, true, "UTF-8").use { errStream ->
                NewModScaffold.runCli(args, outStream, errStream)
            }
        }
        return PackRun(exit, out.toString("UTF-8"), err.toString("UTF-8"))
    }

    private fun runCheckCli(vararg args: String): PackRun {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = PrintStream(out, true, "UTF-8").use { outStream ->
            PrintStream(err, true, "UTF-8").use { errStream ->
                ModCheck.runCli(arrayOf(*args), outStream, errStream)
            }
        }
        return PackRun(exit, out.toString("UTF-8"), err.toString("UTF-8"))
    }

    private fun fixtureZip(): ByteArray = Base64.getDecoder().decode(FIXTURE_BASE64)

    private companion object {
        /** 作者写的、可编译的最小补丁源（app 侧导入段用配套的 mini base 夹具编译）。 */
        private const val AUTHOR_ERB = "@B_HELLO\nCALL A_ONE(3)\nPRINTL HELLO_PATCH\nRETURN 0\n"

        /** 骨架自述版本（NewModTemplates.kt 的 const val VERSION；元数据条目校验用）。 */
        private const val SCAFFOLD_VERSION = "0.1"

        /** 作者放进去的资源相对路径（相对 `<PACKAGE_ID>.assets/`）。 */
        private const val AUTHOR_ASSET_REL = "img/logo.bin"

        /** 包里该资源的完整条目名。 */
        private val AUTHOR_ASSET_ENTRY: String = "$TEST_ASSET_DIR/$AUTHOR_ASSET_REL"

        /** 坏包身份下资源目录同步成的前缀（空+`.assets`）。 */
        private const val BAD_ASSET_DIR = ".assets"

        /** 「一张图」的合成字节（读取侧不校验图片格式）。 */
        private val AUTHOR_ASSET = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)

        /** 夹具漂移提示（两段接力共用一份字节；模板改正文属预期漂移，别当 bug 排查）。 */
        private const val FIXTURE_MISMATCH_HINT =
            "pack-mod 产物与冻结夹具不一致：骨架模板或打包合同改了？属预期漂移，一条命令重钉：" +
                "给测试 JVM 置位 -Dkotera.refreshPackFixture=true（或环境变量 " +
                "KOTERA_REFRESH_PACK_FIXTURE=true）后单跑本类，两份源文件的锚点区会被一起重写；" +
                "详见本文件 FIXTURE_BASE64 的 §刷新夹具"

        /**
         * 真 `pack-mod` 产物（zip 字节，Base64）——第二段 app 导入测试内嵌同一份常量。
         * 内容（条目字典序、时间戳 1980-01-01）：`kotera-pack.json`（打包器写的包级元数据，
         * `{"schema":1,"packageId":"kotera.mymod","version":"0.1"}`）+ `main.ERB`（作者源）+
         * `<PACKAGE_ID>.assets/README.txt`（骨架自带，含 `NewModTemplates.assetsReadmeFaces()`
         * 的设置/服务/耗时/日志四面正文）+ `<PACKAGE_ID>.assets/img/logo.bin`（作者资源）。
         *
         * 本夹具逐字节冻结 scaffold 全部生成物（含 `<pkg>.assets/README.txt`），任何修改
         * `NewModTemplates` 正文的波次都必须同步刷新它（CA 加根条目、CE 补日志面各撞过一次）。
         *
         * §刷新夹具：夹具常量正文夹在两行锚点注释 `// @kotera-pack-fixture-begin` /
         * `// @kotera-pack-fixture-end` 之间。给测试 JVM 置位刷新旋钮 `-Dkotera.refreshPackFixture=true`
         * （或环境变量 `KOTERA_REFRESH_PACK_FIXTURE=true`；Gradle 命令行 `-D` 默认不进 fork 的
         * test worker）后单跑本类 ⇒ 跳过逐字节比对，把真产物按 96 列重写本文件与 app 侧
         * `ModImportAuthorPackEndToEndTest.kt` 的锚点区（两份逐字节相同），再不带旋钮跑一次确认。
         * 清空常量仍会落盘 `<kotera-android>/build/author-loop-fresh.b64`（手工排障用）。
         */
        // @kotera-pack-fixture-begin
        private const val FIXTURE_BASE64: String =
            "UEsDBBQACAgIAAAAIQAAAAAAAAAAAAAAAAAPAAkAZXJhdHctcGFjay5qc29uVVQFAAGANc4Sq1YqTs5IzU1UsjLUUSpITM5O" +
            "TE/1TFGyUkotSiwp18utzM1PUdJRKkstKs7MzwOKG+gZKtUCAFBLBwhOTLDRNwAAADYAAABQSwMEFAAICAgAAAAhAAAAAAAA" +
            "AAAAAAAAAB0ACQBlcmF0dy5teW1vZC5hc3NldHMvUkVBRE1FLnR4dFVUBQABgDXOEq1bbVNTWbb+nl+xi0/SVxK1e7rmdtlW" +
            "ocRuRl68QPfM3LpVVoSoaUNCJaGnna6uCmgggYQA8h4Qgrz5QoKKGBIC/6XNPufk0/yF+6y9zjkJis7cW9M1NSYnZ6+99np9" +
            "1toLb8gT+Zuz/0F/sO8fR0vVpbRMxoy3j7TipJ7JyfKsvlGsHI87HNryS36AVwReFnjvH0fxv/sG/nGUqBSixtt3Mj4i01Og" +
            "MuDpvd9E72hjYzL3UJvdr5QfazMHxklGrUrqE89k7kDmj2RsU5s/MLafyvieViho8bS+9MiBpWFXKHLJdZlf0V/ktf1jfWYV" +
            "PxJ7xReVUvmK0xMOeyNhl6gUxsEJv2r/rM+8kiMxmTuUj+OykOT176NDsrwut4bF/eBPwaaLnku3v+z9CgdPOiqFlPb6RJ/Z" +
            "wUG1naxcmcdmgk7iuett7RO/R2fwPyHjL7TkqLacYWHIyZS+m6gUJ4S3Xo6J99Fh42TSyCa15VUIRx6P66W0ozcYiHh/iThD" +
            "3nBwMNTrDQstmdAzBZk/BCEjX8IxXNhipLo0AyJgC1wZW0Pa+JH+dEjPLBjv8vL4EU7BzyvHK8bbOZsTev94HKeDChwOIT7a" +
            "zhkc8AbONXS5m1va3c7IL5GGRiGEyyWwtdydN8awMqMfFbW50UoJ2pqRmSciMOj3n0nM+4svHAl/QA7EPiRwx+MPe8+kcN/7" +
            "IHyOWKj/DxRkbKf6cMcWDCk3NSqLacjkTDph39+9Zx2Lz6TN7n3qWA5j+5GML0JeMv3cyBWEJX3onrdnidP6rSGZSMHIXHLv" +
            "GD6gzS1rK2tQhf6sqOXe0ofhQ3xwOZ2Cv8t0yn5Jm9iW8QPwo7/colczC/ggR6Zl+h1MxSE3tuVeWo4skj0oTcuJVZy8Gp3E" +
            "Gpk8rMZICs2BvlDQ1weDH9Nm09qjVbY0mZrlo5FVHMSMk1HxlWj3XYU9wPXgEbXnF7+mH2hLLbOvl0ZwTiO/WzlMGNtDtsGK" +
            "9mBflync7kgw5BXkCjdagr200KElHiuaE/JoVns8Ae+rLk6Cu35foHnAh01lOl+NJkhZ1dKCkdug7XPH1fkCxAg5y+UduBkc" +
            "3jh+qM3tUTBp8gz4hPGwLMcyyrhnsIScdjmjzW/zNsbTGB17/kCDFp7uaQsTtksu7zgud3j6vVdavL1+D/zQFwzAuCKKbVCv" +
            "fyxk7olMD1dHk3JsTU6VIWR+Iph98a243HEFp+kQV8QFgc0Qwxz9noDvjjccEWSH8T3R1XOpvbmj9bq7u8f1tZCHB1AdEVDn" +
            "gPbZ3vTlIZD4VtSdP1kpbuuJZ2yYECGOpyfiFD5H95XHK8f9gOdzN5uv3Wj+zn2rteW8+NkbCuMhyP7o7upu7ew4X+P860bx" +
            "K6SyJX5zOORoEVqCvORkUkaPKkdrwg7LTU0Wr3xWcM+hWcYQrPe0VE5JjslWZ3KKsww0ADOEfbBCHLAS/O402RCV8gTFwQ7B" +
            "QRqWV318rI1PG+UyttDSk8gk76PJ6nKUIlpmn1TvGRh4H02xFffe85rskdvtr4IRiKm6sl4dTWtjmw53V1dnF7lV/rD6YgFb" +
            "yfJjeKT4gA3aXZkH1og/N3d1YPPq+iN9dpHc680sWVZ8ozqzyAH2AlyeIziTgzaQACgZjG0qa68UEvAQ+JeWjYPUzxcvkGGz" +
            "GYtgoC3o6RNkTWpPFbGj2susXlqslifFf3/vcne4/tQME0ho2adwahAiUbKrwZjh7yoXwkD0cg47GTtRmZ6z3jwVx8ORkC9w" +
            "N+zsU7aBiFeXc5x3Q15vBD83nBd/vwdbaKiU1+RmGV+9ZCwN33v9/iC+/eShb++HHr8ffvx+6MX7oez7oXxD4xnbBO98Ygcr" +
            "uoJNJTOTa+tw2vJzUwMwPjxce4d4q6woqeSaOWOve57wpzfDXtAJ2dRCXk5uMXFEMyO/CbJnUPN7AncHkbY/yi0fJZo6/vW1" +
            "IcIz92AQkJgLgiJFn8oQdSq39J2p16w8iVWzpXoLQCirrjxBiiAvm3wkLn8r/nDxkuBEwG6FI3Dy4QyAn7R8ysXW77rlcrqa" +
            "CJ5UZ09kcYvWf/3Vh84CrwrecUGEAnG1UhyplEdsEKO9zgrTXuBpcA5sV+cZ2lhZOUTN1eTeq+rKIgI3q0sOjerFdfZQBJXM" +
            "sZ4YRZTQ99do9ducfDV8KuKbb3B8O1zVZo5t4EgiAPLy9UMzYddtTyDgDTkHAnfZEQlwrg2RJ6VN86HQvDtPPqAi4g++Vlp5" +
            "ruEjArBqjz/SAwsg02bAyqwxNw2NdSpv6W4T+ps50Gwnmm6/t98biDiZtgUpKJsQrY+3ajxlP9qTR9XomlzcIRlMku/LzXlt" +
            "LVt9nnTYgIMizLPaZ9iDNpPXkkPa2pE8SuMJ4C+OLjdeGfubZGi5k0qhpBVea6uP7YNp8TmZWquUU1p2BPnGyO2ZKiQlVbBo" +
            "/5kCEmotzEBc9UX6PQPXPb1I4A/MLaCBmx3fYcc/3XTTP3/23r5J0U8WCsj/IA55MVdsmrJUNHI54/gQ1lfDEDDggV9os5oR" +
            "ggE+ta05ym2W4vno7LxWqovXxEPnoLiu1E3SeTMrVLA3rc7GJdqbHTmSJDNSahX/ISrFjUpxupo9hBxwAsEwAIq1sn8w4A54" +
            "bvu9Zm6thYpBH/DjXQBYb+j/bVbIvJ5fun193pu/COXXjZ/YAE9CUATS9ukgB8sbBJWffWEfeASNX0XE13v/WnAwECH40SZ+" +
            "q2V0+6x0Lr/nttd/w/sABcSonJzi8FifqlS8jQO0arvrqIOMoRmz5krnISgrnZGSrd21fBphS1vdNPLr+sSehmNGj5TXV1ff" +
            "VNenVPK7qFCd+v45H/cM9vmCrsg9+JYzePefenim+nxHe3JA1aJ6AooUanG+sLPne3e7+1bzDy2tnRQHLYUK1FMwWwpYR7Ow" +
            "d3151dh7iA+n1awYcQ74PQ/OfUjtvPAHgwMQeiQ06IUSgv5B5fQXnH+8w0mHfsAD9in57rVMz+uTIx9RD0eCA5/PNJ9IPofD" +
            "8D0SzOustpzAibVpQPFVmUugALIgxo/tQi+e6Dvj1vHiDL/4ITkph4uxMTEQ8g4gzrvCEU8IESP5nOL65IRM77En1Ucku2aA" +
            "U3O1IFwOuZKmgnlxR7hUjYGCfHqXlLG4Y6y/QPxh+XJBW1/dEQQ2Jst1IUkzkXxKX5vjwp5gT+5YboxSell9A3BAZ4U5Pixr" +
            "82swCLI1NgQs40YEO51lf0uAjGZp/vIlZ1nj3ZQg7QqkXv0RxRiTIcQGvLCStVgyThYpAG1O6UXUXTFKhIspvbjNTOInIEIj" +
            "nweTDoiy3sJxfoDjUxYORD2ZOsPISdgqCyBeIY/CJll+nwiWivNzDU6nE2kFHH3xhZ2F8VF5wr8pjNKx6r2FDCC9gK/4oI0f" +
            "aRObNSBQy/9xmUMRm9eOCH+zDwO6G7lnxuhz7WlUz+Qh1UrhOW+JhZAcWylB7fikfRoVxRXAxXfQHfCGlCTC3ghhvLACDrD1" +
            "z1RxVgFmQ23WP7HEhLNvwZUc20Hdg2IbAiHXiB4BYBNwTA5VDmMyOYdd2Agrx9sUTox3O3J3AQCO0jA+v4pWTlZQK9T6N8Do" +
            "CIzjKYREbtB8Is+0eHz+Bz2I3rUyzheIdPMJOfh0u3t6Wju+u/XDze+6mlvct65939xxzX0e+OyOZ9BPWeYPF9rOixDQqwpE" +
            "bU7nxQsX2iir3A4G/Z+l5e5ovtrmbqknRuGL1iLJ9J+5tquzre1We2fLKRbUG/Yvt7qaO1o628+LXk+gz9fniXjDeMePtNZ5" +
            "5xwMt5E2AOw+k36P+y899aQbGs7o9VAqWn7JSiTHKq+fKnlMC3FClp8TYj3Cs+sPAl6vSvLJOIWhl1s6ak4y9MxZ9EnA6kBY" +
            "RHWE/ZmkR9pWDxw1MzaDNgB7bFOmn0LlZoJVFsYWqc0QMFEoHQifrCdD/UOkueiRfvQYlkdlN/IddQySVNrEF7HGEsYEvK06" +
            "mkIBraEwnUFFHOcGzHJKjmXZlWC0qht7Ixjx+wKCf+IKdUoWHmpzh1bFonqxTyizJ4ep2zpBbFvyGaO67SBu7B9iBblie53D" +
            "IVF6+prvAMSYdRhYE3d8gb4P61Nv6Gcf9eMGBm/DRO6da3/w52DI39fNz7/5Bn4dDp9HBTDgP2+vslusZEo/e/zCJAOD+Ygw" +
            "bXo2VbMmhVYqxSKf/VSjD6bFZ+VaC9GDApclI4p1G0t0Mn4yf6DOB5mhPFtEctOHqREp00n1ssLGqQIUQ4E0lzCexhi9Yz+t" +
            "tCRTb7TpjepMlKmp4HtmMoc2baFT9D2epxiUp69QN3WnpnaAe4G+Cf2iYlhOsII5iitjMKLzYNc0hnwJiQ82CWv6+eKXgnry" +
            "I4sIdYTSFvKV8rIRjalXE2alQEz5oejeB73AVC4FP/HPvWCQ/vH+jNJIyAyK3OeQAEpaxEJ8VhbH4RaFiLG/RXWwIo6NkM/x" +
            "Iv367hVCY6WwBIZh4UZ2Ey+rDHrKaiK+fnigM+yBVXi5HUyKTCZEJBjx+Ds8gWBYIFmr/m+G3Q4HRYHMCkZtZWQJF8HvuUVF" +
            "XjSWOd0sNndBgeeNmGCNdinEqDRTRs00QYc0UX4lH4POC7OD+AlavcFQ37kGz2DkXjAESE/5AHh/AJA+QFw3fhzsEuMsM9if" +
            "/nLmY5r9Xk94kFo7HxOlSqAv2B3s90buUahtFL8xjCTgH+UQAoUD77NmHA69pO4e1her06uKox4fEC68XnW0AWNewAxlcYsq" +
            "wGNq6ArC2GTc4d7ggJeqVn2RTJww4sVLfzTbFvRgnwmGTQ+hVApECVYEL6X2RXxPXPrD1wLBglp9/Bx+oIAK8FpZn93khrC+" +
            "PE7dYGUxBPqoJ0264GA3vylP5tm+LWH5Abe8IQKayui0iWmULQqbJhnMnVnrOLhVA/M7TQe55U7QgmEu8TdPKFD75g2FgiH+" +
            "SklwMOxtJCTNPbs8aqUSNRwBFN9Cp2Ngk+6vThVixHkSpiSzTwhHquMQiZnVSnFb3OTo16Y4QXhNEJMrWT0Lk5zDwurCa2jU" +
            "PKdaK+Pv9PgIYvLdXk9E4bc5LbbOqMZ0rSYF71eyVtP/woULdstpSYs/1+Z2K4UiNU/rfkLkeB9NotY8x280qs5sUp2Zeuzm" +
            "usNxUqjCjBTYaDO2E0QybQgAOu4LX/V7AvdhoJXCDKA9i41hEUPLSmFdHj00G0ypNYJZs3vV9RXYokXTDDSmpiCYKAI0s0uv" +
            "7z5VvcakcTBWXZwkjtQTJq/uXp6jHuESQMYeyqkxY3fLQV4IBnFMFmW9fPAiKZBuMpCJJ/TSLqcMy/5MSExYJZskKSRSKAm1" +
            "sSkZPxAdtFwVWSmrVaYlopXSprnP1hAjYtoZKj7JQlLAxWQ6e1P4AJIsbfO+j+vfYOB6iBpRLsEQFMEODksIuPwYH4z8LF3F" +
            "pJSffHMPvh3yNAGgEaCBo+2hkOJLiGp0ksTArdjyLBimg8yppqdyPat1q7r84HWD0C4bqEL4ZJGA99jTvsK85wn1eQNstuca" +
            "uRDBVjJN121I3aZ5k2hdbGRm2KEqQo6keHtR54nuQCTk84a56V6cRgRjp/fVuidhu6XyPRIU3SOr+vCznR9Bce3UDVB9PaHC" +
            "gmqs6JlCpZyqTj+Tu7CnJIkqFrfaFBNW62npU4UIL1eFptWtSqQ4FZq9a4uCWRlYZ6KTnKvrEN285wl7nTe73I3/ah+hdjml" +
            "+GFOtO1yXXb5pAw/sfOvjACarpza6IxGHIGpDWqN1G3NyZL+qyPe5Q2jCHBe6+wAev/B/X9sldjLqBjPJuERrR09KG5/uNkD" +
            "/e4iQuJRl/tmW/M1vJOehErBwm+UAqfscoC5U1e8L/iOCv8POdElwHJRNSySZpNt4QD5lG3BXq4cNMM+qM0cUHprPa3Gayxt" +
            "x2mjbe3DlqoNS/jKE7rrjYTxaSDk6/eEHvSoB/SdpI9/Q94Bv6fX28cCMxs3inMAIAe0A1m0tPbQVdfvI9MCD9S/7c2t5oPO" +
            "7h71gQqlNne7u6PHRmeEQoeWtPkh4x0Fag5OJBCUF+WcNr6FGE9FU+mxnpvHQy1zoqXW2WcdagcKfBtzdDuu3uG7YwgNZs5t" +
            "KeJWOSV5GTFnehSy/H7eyGUBaklhBLQ+37E148C42TRXVIg3S4mVUskugv49YUARhD0gfZiq3y5XH5YpDCAYf+z4Zzn7FONQ" +
            "8/5rm8ATKjgKqKUpmVuyTa3WJPgpeJsL25bm1ra/3uppvXbjPAHv0IMWzwMqti+2Nf5rTsIpk5ttUC3HJexArsxbfN/ZeeNW" +
            "T3PXd27U5WSxtstfb/0LP+kc4CtnmGcw5Is8IAYuNJqg3BZLPX7HAVA+U2H2wTEojLi+ULkL3Cjpii9chFrP4p4EZMURWxV1" +
            "26hapBa8zjW4f4RpX2/t6u4BMnPTr1cHe+97I86Ozq725jbaXT39MPL8VkeURFNH80MhOQOwpo8lRaTpmUUZxHyBQe8pysqd" +
            "w87w4O1wb8h323vu6qDPj9eYTkvzX291Yw/ewRLU/KZxfKjPJpWU/s13Ff/C1YQ6PeLFD7famq+62/75vQR4prp4tMQMm95K" +
            "rVFk8n6qRDe2qUFSnqYyBDl/ddMcGVEvmlXb+BGV2JZjoNauLj6S0UW+T6RBCg5+lGnWqwsxGuoqFR22BOFh9Nnd0YJPzdco" +
            "MFIljGIit4TYxKsJ1FjZnBruyy+1N+sgqTo4RM9MmviqGNT2j1G7I2KaaA5gjmpvlfYQEszOQpcSIscTQjUKsrX4wireIExw" +
            "/SUGA5a0KVTNrAIHUvtZdbrJ5CGhzbIFG5GDEEjgaJVStHIYVw3dR6DMX6kbuVxUmShuBdYpYDUVBjP8q4yB8FKlcMznqxQ2" +
            "VNFj3n+xBQtCaJmctjYqR8sIxjSel9imrnVCTVul8zicykNCX91FtoBsu+/7BjpDvru+gMcvjHdv7JWc7ynvEOVPEZ6cIMIT" +
            "q/ycy0azl11K8TsAoyip4PYUmkODgc7AdY/Pj3KYd6jOUN8NGxCgehVVFdYiSXLliWl5ijRHWhLQUtrsB6QX7FsWAHkNMo3t" +
            "VDMj1NFJzdqiEeJi4weR4X4g+LfA9cGAcpAbPK1GVqyW03mQOI+iLuihUniNUkIrbZDZlVMUfOfTFhK61Chgzsh7dNevZm1q" +
            "6YTOqiK0ajhaJmohz1i8UpywTsTEvmz8VPgC9fNmgiT3BEEEW1q88UifHJGLO2r9V2evt2aN+ICTSRYmT+JBJeSp00+M8ta3" +
            "VBaxS04mhZ0m8Kg6XCJjU4UQdjLyW5SRrekuCpg0TkRduI19mDndLCSHqWJWtxswamNsWPmAut1JUE+spC7G1aApGeFVKIo8" +
            "u7AlVNPPS7Mwv5yaP9AWc9XokjB7rlC4cHddJS8ysfoEz7ZSqcXEYzs0Kaq8nkOBaL7ZqjDkcYbKIdpWGLlnlfIaXW9YbS2r" +
            "4cpUHKptFFUVaz1jCb7GsgZjKUSYW/E10UlG3xlHpDDeTdEcX+6hPTDH7V57VJaKQtU7YgBMct6lWQHH71NrgqrAoyhE+rHg" +
            "IFUtWlKjZ3QlTHIhzpzU0VUdFLNsi73hYPv7VFbUd7A/RVSmsmDbQb1KVd0gD9Cr2Rxxf5JFAsdLOBIzSihqaEnmIPMU97TB" +
            "L+WEV1ECTk9jRrlMvdA3O9qjNPup9npRz72i27nDVbOnM/5SfzHOIqOTMzs0hlicoSsn1GwrD1UzIGm9lJT7z7TiQxqPKGwZ" +
            "b/doGhJbKoRkTw+qziy0WymOGNtPtZVNmAePGVoHsUwyyjLXj+bqteyg+zRrMrO75Yby6L4/Ur+9Nkp8NGfkp3j2D9pCBhDK" +
            "PuyJzu4IXSaqpQQU+gS/CxlT63Y54TA3FOawbzrPtxlybpgzB8gpZKomkOjiEaksZnb4+dLK1OOueZPHtw0sezoujbtRv4Na" +
            "MkhkoKfSjMKol+uOd8V1mxhsigSD/rDrMs/LXXHhwE1Nft/tD95FDoncCYb6wy4PP2768ivro/MnT0j8j1kqNjUFByMDgxGh" +
            "qLvoOPzJPLjrvvI3V7/HFyCkoSS5kK+97qpTCdnS8kvOsFTpWYIQ1/+LwIEtCW6JqMahmQPqpzPaqffKqi8mWfWUqxEkXg1r" +
            "hRhShx3FnT+FgwGHnE7WG4bgqXjWNy8TalweoWKDkPpKFtok34C88YPQ1g714jbr8xRlQc37wqa2diT+1E34JumgTFJM67Ft" +
            "Gr9dWa9mi6o/HrfGQ1FyDvh+NL+QuSwPYVndM5DkGTN2/Nqgu2lCaibScapiIkhDVZ09jQqKANihBwNBH90TmNNvE7Z86e2m" +
            "prpXeJ4ZuUINPijb+lUZQIO9f8M3on5GpuE8/26ei3694LxoPa2R/mAZK6/BbALULH+Jx2J5ouyuN1Cbib1seqryrytsj+Iy" +
            "3nVCNfS9N9jnxQNbj1fqbLfuiB9b0Km/hrCXCzY+beaArGNjznrMRkCSow2dap0yFPJZgOPoZDV7yPMDqpNtvvN7YoPHOBAy" +
            "HaeNR/104T+/Nsfh8UJN2TRfoM7NfzTBYwV4o16t5XV97KBSKDoumxOKdAGYuuK8zPCeEjq+CjW1PUH1fWkDKape1ZTb0s/1" +
            "0qIlRkpw6lttHwIY8TmZThGMWqEgBQul2Kq9mQVUVEPzFPGq0Sh0SJ0Y9dcdFK4m4/AMfo6MIC7iR3Mfno6iNo81Hy93F+Bu" +
            "tZcvqak5K0BQmqWBxiW+KRXukAcapPl9AAl1q9kraFglPWxP/hFjSgLVrTme3WSx0ASBCq58M4gcZN4hxnb17VTlcByyJhfg" +
            "vVnI5tSGurauxWGhrjUpJ57eWQ3pUGY02RR184hUSR0Ny0JBDRwqyBtfkdvjMjln/8QTnalRmBuZwcQ0xOzQZg6twXLqXGhz" +
            "e5y7OCEM8SN2otpX/sub1BvEGcr5nJg5RCcT9X+FA+nrGQLjBAGwCjCTf90A4NlRf4MDcutPVNm3QCNIuXF9lkA+D8rTLMzM" +
            "KzNpLa/SdevMAY2ZJxN8JYq4bAseLxjjmzJOcEqOjhBGePycUFqpTL6UG9LGp8kQk8v0VWnJQQVKZg2CJ4CK2kzd7ZIzKjNI" +
            "yfg8qlZWJMXxY0IilDcVs2xbcmOJrkuZ2aVH9dIwQDQZ49yhLT8n68wtWXe51s0B4zXSSJ6wI4MQGAfp8J8hM21r2NiOMz4z" +
            "27M0dZDQ1gpqTpjui5/G7D+W+n1kmnEmPiCeGPkhgtB2vCIXwdEpKpFETzLWINdSPRdGdrNSoNHSdnVPypRNiBhNcMZLUvWt" +
            "mKmuP1IcDjFWpNY61VBkYsZkWRkH3ZY/JXEWhuUyDU7X78YPiTz7DZ0zyeiTYbD9gvqztHHYAfd6wYF5CIAyVMnqNVl8bC+v" +
            "PyKWO4AXGaXT5Yc6FAyNL+4UMl8yi0uAR3zOr7Dv8d970SBldBuAF7GdSk91F8RE+ALtvVLm54yM4DWcUU7m5dCy/Tq5OVt3" +
            "5WgBR1ITbCYax9twYgUDVJPiI6BtcQ78MWHRsoac7EKBfNK8qsmYtojoAzI0zc9/jQd5cuxV0NyuVPCOWj/B1ycf7M/WbVnZ" +
            "KQs6xYiRH9PmdvlQDtuG1ZVeHmFCXV4l9OVxk1soPPZGBWjqCYhTpLi9YA3ODLGcqd09mecZOBBWsaFo5LLUrED6UsNgleNt" +
            "VLoEsz6nITuk18d5Njac1Jpx44MqOe2wPGiC8mSFgsXkBLMNOyWjGTdl6WDATjZpTRvVwsP/AlBLBwiyZzJBbhwAALA5AABQ" +
            "SwMEFAAICAgAAAAhAAAAAAAAAAAAAAAAAB8ACQBlcmF0dy5teW1vZC5hc3NldHMvaW1nL2xvZ28uYmluVVQFAAGANc4S6wzw" +
            "c+flkuJiZGIGAFBLBwgxW2vEDQAAAAsAAABQSwMEFAAICAgAAAAhAAAAAAAAAAAAAAAAAAgACQBtYWluLkVSQlVUBQABgDXO" +
            "EnNwivdw9fHx53J29PFRcIz393PVMNbkCgjy9AvxUQBLxQc4hjh7cAW5hoQG+SkYcAEAUEsHCPoFdLMyAAAAMwAAAFBLAQIU" +
            "ABQACAgIAAAAIQBOTLDRNwAAADYAAAAPAAkAAAAAAAAAAAAAAAAAAABlcmF0dy1wYWNrLmpzb25VVAUAAYA1zhJQSwECFAAU" +
            "AAgICAAAACEAsmcyQW4cAACwOQAAHQAJAAAAAAAAAAAAAAB9AAAAZXJhdHcubXltb2QuYXNzZXRzL1JFQURNRS50eHRVVAUA" +
            "AYA1zhJQSwECFAAUAAgICAAAACEAMVtrxA0AAAALAAAAHwAJAAAAAAAAAAAAAAA/HQAAZXJhdHcubXltb2QuYXNzZXRzL2lt" +
            "Zy9sb2dvLmJpblVUBQABgDXOElBLAQIUABQACAgIAAAAIQD6BXSzMgAAADMAAAAIAAkAAAAAAAAAAAAAAKIdAABtYWluLkVS" +
            "QlVUBQABgDXOElBLBQYAAAAABAAEAC8BAAATHgAAAAA="
        // @kotera-pack-fixture-end

        /** 刷新旋钮的系统属性名（`-Dkotera.refreshPackFixture=true`）。 */
        private const val REFRESH_FLAG = "kotera.refreshPackFixture"

        /** 刷新旋钮的等价环境变量名（Gradle 命令行 `-D` 默认不进 fork 的 test worker）。 */
        private const val REFRESH_ENV = "KOTERA_REFRESH_PACK_FIXTURE"

        /** 夹具常量区起始锚点行（含行首缩进与换行：KDoc 散文里的同名字样不会被误认）。 */
        private const val FIXTURE_ANCHOR_LINE_BEGIN = "\n        // @kotera-pack-fixture-begin\n"

        /** 夹具常量区结束锚点行，形式同 [FIXTURE_ANCHOR_LINE_BEGIN]。 */
        private const val FIXTURE_ANCHOR_LINE_END = "\n        // @kotera-pack-fixture-end\n"

        /** 重写夹具常量的每行 Base64 字符数（`"…" +` 拼接线口径）。 */
        private const val FIXTURE_BASE64_LINE_WIDTH = 96

        /** 本文件里夹具常量区所在源文件（相对 `<worktree>/kotera-android`）。 */
        private const val MODGEN_FIXTURE_SOURCE =
            "tools/modgen/src/test/kotlin/com/kotera/port/modgen/AuthorClosedLoopSmokeTest.kt"

        /** app 侧同一份夹具常量区所在源文件（相对 `<worktree>/kotera-android`）。 */
        private const val APP_FIXTURE_SOURCE =
            "app/src/test/kotlin/com/kotera/port/android/ModImportAuthorPackEndToEndTest.kt"

        /**
         * 刷新旋钮：JVM 见到 `-Dkotera.refreshPackFixture=true`（系统属性优先）或
         * `KOTERA_REFRESH_PACK_FIXTURE=true`（环境变量等价入口）时置位；缺省不置位。
         */
        private fun refreshRequested(): Boolean =
            System.getProperty(REFRESH_FLAG) == "true" || System.getenv(REFRESH_ENV) == "true"

        /**
         * 把真产物 [bytes] 的 Base64 重写进两份源文件的锚点区（本文件 + app 侧），两处逐字节相同。
         * 内容未变时不落盘 ⇒ 连续两次带旋钮跑不再产生 diff（幂等）。
         */
        private fun refreshPackFixtureSources(bytes: ByteArray) {
            val base64 = Base64.getEncoder().encodeToString(bytes)
            val block = fixtureBlock(base64)
            rewriteFixtureRegion(repoRoot().resolve(MODGEN_FIXTURE_SOURCE), block)
            rewriteFixtureRegion(repoRoot().resolve(APP_FIXTURE_SOURCE), block)
            println(
                "pack-mod 夹具已按真产物刷新（本文件 + $APP_FIXTURE_SOURCE，${base64.length} 字符、" +
                    "两份逐字节相同）；请去掉 $REFRESH_FLAG 重跑确认",
            )
        }

        /** 渲染锚点区正文：常量声明 + 每行 96 字符的 `"…" +`（末行不带 `+`）。 */
        private fun fixtureBlock(base64: String): String {
            val chunks = base64.chunked(FIXTURE_BASE64_LINE_WIDTH)
            val body = chunks.mapIndexed { index, chunk ->
                val suffix = if (index == chunks.lastIndex) "" else " +"
                "            \"$chunk\"$suffix\n"
            }
            return "        private const val FIXTURE_BASE64: String =\n" + body.joinToString("")
        }

        /** 把 [file] 两个锚点行之间的正文换成 [block]；内容相同不落盘，换行符沿用原文件。 */
        private fun rewriteFixtureRegion(file: Path, block: String) {
            val raw = Files.readString(file)
            val newline = if (raw.contains("\r\n")) "\r\n" else "\n"
            val text = raw.replace("\r\n", "\n")
            val beginAt = text.indexOf(FIXTURE_ANCHOR_LINE_BEGIN)
            require(beginAt >= 0) { "夹具起始锚点缺失：$FIXTURE_ANCHOR_LINE_BEGIN @ $file" }
            val bodyStart = beginAt + FIXTURE_ANCHOR_LINE_BEGIN.length
            val endAt = text.indexOf(FIXTURE_ANCHOR_LINE_END, bodyStart)
            require(endAt >= 0) { "夹具结束锚点缺失：$FIXTURE_ANCHOR_LINE_END @ $file" }
            val updated = (text.substring(0, bodyStart) + block + text.substring(endAt + 1))
                .replace("\n", newline)
            if (updated != raw) Files.writeString(file, updated)
        }

    }
}

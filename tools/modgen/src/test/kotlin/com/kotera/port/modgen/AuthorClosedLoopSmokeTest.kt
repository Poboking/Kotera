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
            "UEsDBBQACAgIAAAAIQAAAAAAAAAAAAAAAAAQAAkAa290ZXJhLXBhY2suanNvblVUBQABgDXOEqtWKk7OSM1NVLIy1FEqSEzO" +
            "TkxP9UxRslLKzi9JLUrUy63MzU9R0lEqSy0qzszPA0oY6Bkq1QIAUEsHCKQMWaM4AAAANwAAAFBLAwQUAAgICAAAACEAAAAA" +
            "AAAAAAAAAAAAHgAJAGtvdGVyYS5teW1vZC5hc3NldHMvUkVBRE1FLnR4dFVUBQABgDXOEq1bbVNTWbb+nl+xi0/SVxK1e7rm" +
            "dtlWocRuRl68QPfM3LpVVoSoaUNCJaGnna6uCmgggYQA8h4Qgrz5QoKKGBIC/6XNPufk0/yF+6y9zjkJis7cW9M1NSYn+6y9" +
            "9np91tqL+8GIN+Rx9j/oD/b942ipupSWyZjx9pFWnNQzOVme1TeKleNxh0NbfskPsERgscC6fxzF/+4b+MdRolKIGm/fyfiI" +
            "TE+ByoCn934TrdHGxmTuoTa7Xyk/1mYOjJOMeiupTzyTuQOZP5KxTW3+wNh+KuN7WqGgxdP60iMHXg27QpFLrsu8RH+R1/aP" +
            "9ZlV/EjsFV9USuUrTk847I2EXaJSGAcnvNT+WZ95JUdiMncoH8dlIcnvv48OyfK63BoW94M/BZsuei7d/rL3Kxw86agUUtrr" +
            "E31mBwfVdrJyZR6bCTqJ5663tU/8Hp3B/4SMv9CSo9pyhoUhJ1P6bqJSnADBekEm3keHjZNJI5vUllchHXk8rpfSjt5gIOL9" +
            "JeIMecPBwVCvNyy0ZELPFGT+EJSMfAnncGGPkerSDIiAL7BlbA1p40f60yE9s2C8y8vjRzgGP68crxhv52xWaP3xOI4HHTgc" +
            "Qny0nTM44A2ca+hyN7e0u52RXyINjUIIl0tga7k7b4zhzYx+VNTmRislqGtGZp6IwKDffyYx7y++cCT8ATkQ+5DAHY8/7D2T" +
            "wn3vg/A5YqH+P1CQsZ3qwx1bMKTd1KgspiGTM+mEfX/3nnUsPpM2u/epYzmM7Ucyvgh5yfRzI1cQlvShfN6eJU7vbw3JRApW" +
            "5pJ7x3ACbW5ZW1mDKvRnRS33lj4MH+KDy+kU/F2mU/YibWJbxg/Aj/5yi5ZmFvBBjkzL9DuYikNubMu9tBxZJHtQmpYTqzh5" +
            "NTqJd2TysBojKTQH+kJBXx8sfkybTWuPVtnSZGqWj0ZWcRAzTkbFV6LddxX2AN+DS9SeX/yafqAttcy+XhrBOY38buUwYWwP" +
            "2QYr2oN9XaZwuyPBkFeQL9xoCfbSiw4t8VjRnJBHs9rjCbhfdXES3PX7As0DPmwq0/lqNEHKqpYWjNwGbZ87rs4XIEbIWS7v" +
            "wM/g8cbxQ21uj6JJk2fAJ4yHZTmWUcY9g1fIa5cz2vw2b2M8jdGx5w80aOHpnrYwYfvk8o7jcoen33ulxdvr94Q8EV8wAOOK" +
            "KLZBvf6xkLknMj1cHU3KsTU5VYaQ+Ylg9sW34nLHFZymQ1wRFwQ2QxBz9HsCvjvecESQHcb3RFfPpfbmjtbr7u4e19dCHh5A" +
            "dURAnQPaZ3vTl4dA4ltRd/5kpbitJ56xYUKEOJ6eiFP8HN1XHq8c9wOez91svnaj+Tv3rdaW8+JnbyiMhyD7o7uru7Wz43yN" +
            "868bxa+Qypb4zeGQo0VoCfKSk0kZPaocrQk7Ljc1WbzyWcE9x2YZQ7Te01I5JTkmW53JKc4y0ADMEPbBCnHASvC702RDVMoT" +
            "FAg7BEdpWF718bE2Pm2Uy9hCS08ilbyPJqvLUYpomX1SvWdg4H00xVbce89rskdut78KRiCm6sp6dTStjW063F1dnV3kVvnD" +
            "6osFbCXLj+GR4gM2aHdlHnhH/Lm5qwObV9cf6bOL5F5vZsmy4hvVmUUOsBfg8hzCmRy0gQxA2WBsU1l7pZCAh8C/tGwcpH6+" +
            "eIEMm81YBANtQU+fIGtSe6qIHdVeZvXSYrU8Kf77e5e7w/WnZphAQss+hVODEImSXQ3GDH9XyRAGopdz2MnYicr0nLXyVBwP" +
            "R0K+wN2ws0/ZBiJefdJx3g15vRH83nBe/P0ejKGhUl6Tm2V89ZK1NHzv9fuD+PaTh769H3r8fvjx+6EX74ey74fyDY1n7BO8" +
            "86ktrPgKRpXUTL6t42nLz00dwPzwcO0dIq6yo6SSbOaMze55wp/ZDZtBLWRWC3k5ucXUEdCM/CbonkHO7wncHUTq/ii9fJRr" +
            "6g6grw0RprkHm4DMXBAV6fpUkqjTuqXyTL1y5Umsmi3VGwGiWXXlCbIEOdrkI3H5W/GHi5cE5wL2LByB8w8nAfyk5VMudgDX" +
            "LZfT1UQQpTp7Iotb9P7XX33oL3Cs4B0XZCgQWivFkUp5xAYy2uusME0Gzgb/wHZ1zqGNlZVP1LxN7r2qriwidrO+5NCoXlxn" +
            "J0VcyRzriVEECn1/jd5+m5Ovhk8FfXMFh7jDVW3m2AaPJAKgL18/NBN23fYEAt6QcyBwl32RQOfaEDlT2rQfis678+QGKij+" +
            "4GulN881fEQAdu3xR3pgAWTcDFqZNeamobFO5S3dbUJ/Mwea7UTT7ff2ewMRJ9O2UAUlFKL18VaNp+xHe/KoGl2Tizskg0ly" +
            "f7k5r61lq8+TDhtzUJB5VvsMe9Bm8lpySFs7kkdpPAEExtHlxitjf5MMLXdSKZS0wmtt9bF9MC0+J1NrlXJKy44g5Ri5PVOF" +
            "pKQKXtp/prCEehdmIK76Iv2egeueXuTwB+YW0MDNju+w459uuumfP3tv36QAKAsFQAAQh7yYKzZNWSoauZxxfAjrq8EIGPDA" +
            "L7RZzQjBAJ/a1hylN0vxfHR2XivbxWvioXNQaFfqJum8mRUq3ptWZ0MT7c2OHEmSGSm1iv8QleJGpThdzR5CDjiBYCQAxVoA" +
            "IBhwBzy3/V4zvdZCxaAPEPIuMKw39P82KyRfzy/dvj7vzV+E8uvGT2wQoMDWS+n8gygH0xsEmZ99YR+YBJFfRcTXe/9acDAQ" +
            "IQjSJn6rZXX7sHQwv+e213/D+wBFxKicnOL4WJ+uVMSNA7hqu+sohoyhGbPwSuchKSulkZat3bV8GnFLW9008uv6xJ6Gc0aP" +
            "lNtXV99U16dUAryokJ36/jkn9wz2+YKuyD04lzN495+6eKb6fEd7ckAlo3oCihRrcb6ws+d7d7v7VvMPLa2dFAgtjQrUVLBb" +
            "ilhHszB4fXnV2HuID6f1rBhxDvg9D859SO288AeDAxB6JDTohRKC/kHl9Recf7zDWYd+wAN2KvnutUzP65MjH1EPR4IDn081" +
            "n8g+h8NwPhLM66y2nMCJtWnA8VWZS6AIsmDGj+1CL57oO+PW8eIMwfgheSnHi7ExMRDyDiDQu8IRTwghI/mcAvvkhEzvsSvV" +
            "hyS7boBXc8UgXA65kqaqeXFHuFSdgap8epeUsbhjrL9AAGL5clFbX+ERDDYmy3UxSTPRfEpfm+PqnqBP7lhujFJ+WX0DeEBn" +
            "hTk+LGvzazAIsjU2BLzG3Qj2Osv+lgAbzfr85UtOs8a7KUHaFci9+iMKMiZDCA5YsJK1WDJOFikCbU7pRdReMcqEiym9uM1M" +
            "4iegQiOfB5MOiLLewnF+AORTFg5UPZk6w8hJ2CoNIGAhkcImWX6fiJaK83MNTqcTeQUcffGFnYbxUXnCvymO0rHqvYUMIL2A" +
            "r/igjR9pE5s1JFADAHGZQyGb144Ig7MPA74buWfG6HPtaVTP5CHVSuE5b4kXITm2UoLb8Un7NCqMK5CL76A74A0pSYS9EQJ5" +
            "YYUcYOufqeSsIsyG26x/YokJZ9+CKzm2g9oHBTcEQq4RPQLIJuSYHKocxmRyDruwEVaOtymcGO925O4CEBzlYXx+Fa2crKBe" +
            "qPVwgNMRGMdTCIncpPlEomnx+PwPehC9a6WcLxDp5hNy8Ol29/S0dnx364eb33U1t7hvXfu+ueOa+zwA2h3PoJ/SzB8utJ0X" +
            "IcBXFYjanM6LFy60UVq5HQz6P0vL3dF8tc3dUk+Mwhe9iyTTf+a7XZ1tbbfaO1tOsaBW2L/c6mruaOlsPy96PYE+X58n4g1j" +
            "jR95rfPOORhuI20A3H0m/R73X3rqSTc0nNHvoVS0/JKVSI5VXj9V9pgW4oQsPyfEeohnVyCEvF6V5JNxCkMvt3TUnWTombPo" +
            "k4DVgfASFRL2Z5IeaVs9cNTM2AzaQOyxTZl+CpWbCVZZGFukNkPIRMF0QHyyngw1EZHmokf60WNYHpXeyHfUNUhSbRNfxDuW" +
            "MCbgbdXRFIpoDcXpDKriODdhllNyLMuuBKNVLdkbwYjfFxD8E1epU7LwUJs7tEoW1ZB9Qpk9OUwt1wli25LPGFVuB3Fj/xBv" +
            "kCu21zkcEqWnr/kOgItZiIE1cccX6PuwRvWGfvZRT25g8DZM5N659gd/Dob8fd38/Jtv4Nfh8HmUAAP+8/Zbdp+VTOlnj1+Y" +
            "ZGAwHxGmTc+malal0EqlWOSzn2r2wbT4rFxsIXpQ4LJkRLFuY4lOxk/mD9T5IDPUZ4tIbvowNSNlOqkWK3CcKkAxFEhzCeNp" +
            "jOE79tNKSzL1RpveqM5EmZoKvmcmc2jTFjpF3+N5ikF5+gp1U4dqagfAF/Cb4C9KhuUEK5ijuDIGIzoPdk1jyJeQ+GCTsKaf" +
            "L34pqDE/sohQRyhtIV8pLxvRmFqaMEsFYsoPRfc+6AWmcin4iX/uBYP0j/dn1EZCZlDlPocEUNMiFuKzsjgOt6hEjP0tKoQV" +
            "cWyEfI6F9Ou7VwiNlcISGIaFG9lNLFYZ9JTVRHz98EBn2AOr8HJLmBSZTIhIMOLxd3gCwbBAslY94Ay7HQ6KCpkVjOLKyBIu" +
            "gt9zm4q8aCxzumFs7oIKzxsxwRrtUohRbaaMmmmCDmmi/Eo+Bp0XZhfxE7R6g6G+cw2ewci9YAiQnvIBAP8AIH2AuG78ONgl" +
            "xllmsD/95czHNPu9nvAgtXc+JkqVQF+wO9jvjdyjUNsofmMYScA/yiEECgfeZ804HHpJ3T+sL1anVxVHPT4gXHi96moDxryA" +
            "GcriFpWAx9TUFYSxybjDvcEBL5Wt+iKZOGHEi5f+aPYt6ME+EwybHkKpFIgSrAh+lfoX8T1x6Q9fCwQLavfxc/iBAirAa2V9" +
            "dpObwvryOHWElcUQ6KO+NOmCg938pjyZZ/u2hOUH3PKGCGgqo9MmplG2KGyaZDB3Zq3j4F4NzO80HeSWO0ELhrnE3zyhQO2b" +
            "NxQKhvgrJcHBsLeRkDT37fKolUrUdARQfAudjoFNusQ6VYgR50mYksw+IRypjkMkZlYrxW1xk6Nfm+IE4TVBTK5k9SxMcg4v" +
            "VhdeQ6PmOdW7Mv5Oj48gJt/t9UQUfpvTYuuMakzXalLwfiVrNf4vXLhg95yWtPhzbW63UihSA7XuJ0SO99Ekas1zvKJRdWeT" +
            "6szUZzffOxwnhSrMSIGNNmM7QSTThgCg477wVb8ncB8GWinMANqz2BgWMbSsFNbl0UOzw5RaI5g1u1ddX4EtWjTNQGNqCoKJ" +
            "IkAzu7R896nqNiaNg7Hq4iRxpJ4weXX/8hz1CJcAMvZQTo0Zu1sO8kIwiGOyKOvlg4WkQLrNQCae0Eu7nDIs+zMhMWGVbJKk" +
            "kEihJNTGpmT8QHTQ66rISlm9Mi0RrZQ2zX22hhgR085Q8UkWkgIuJtPZm8IHkGRpm3d+XP8GA9dD1IlyCYagCHZwWELA5cf4" +
            "YORn6Tompfzkm3vw7ZCnCQCNAA0cbQ+FFF9EVKOTJAZuxpZnwTAdZE51PZXrWc1b1ekHrxuEdtlAFcIniwS8x572NeY9T6jP" +
            "G2CzPdfIhQi2kmm6ckPqNs2bROtiIzPDDlURciTF24s6T3QHIiGfN8yN9+I0Ihg7va/WPgnbPZXvkaDoMlnVh59t/QiKa6du" +
            "gerrCRUWVGNFzxQq5VR1+pnchT0lSVSxuNWmmLB6T0ufKkT4dVVoWu2qRIpTodm8tiiYlYF1JjrJuboW0c17nrDXebPL3fiv" +
            "9hFqF1SKH+ZE2y7XZZdPyvATO//KCKDpyqmNzujEEZjaoNZI3dacLOm/OuJd3jCKAOe1zg6g9x/c/8dWif0aFePZJDyitaMH" +
            "xe0PN3ug311ESDzqct9sa76GNelJqBQs/EYpcMouB5g7dc37gu+p8P+QE90CLBdVwyJpNtkWDpBP2Rbs15WDZtgHtZkDSm+t" +
            "p9V4jaXtOG20rX3YUvVhCV95Qne9kTA+DYR8/Z7Qgx71gL6T9PFvyDvg9/R6+1hgZuNGcQ4A5IB2IIuW1h667vp9ZFrggfq3" +
            "vbnVfNDZ3aM+UKHU5m53d/TY6IxQ6NCSNj9kvKNAzcGJBILyopzTxrcQ46loKj3Wc/N4qGVOtNQ6+6xD7UCBb2OObsjVGr4/" +
            "htBg5tyWIm6VU5KXEXOmRyHL7+eNXBaglhRGQOvzLVszDoybXXNFhXizlFgplewi6N8TBhRB2APSh6n67XL1YZnCAILxx45/" +
            "lrNPMQ41b8C2CTyhgqOAWpqSuSXb1GpNgp+Ct7mwbWlubfvrrZ7WazfOE/AOPWjxPKBi+2Jb47/mJJwyudkG1XJcwg7kyrzF" +
            "952dN271NHd950ZdThZru/z11r/wk84BvnaGeQZDvsgDYuBCownKbbHU43ccAOUzFWYfHIPCiOsLlbvAjZKu+MJFqPUs7klA" +
            "VhyxVVG3japFasHrXIP7R5j29dau7h4gMzf9enWw97434uzo7GpvbqPd1dMPI89vdURJNHU0PxSSMwBr+lhSRJqeWZRBzBcY" +
            "9J6irNw57AwP3g73hny3veeuDvr8WMZ0Wpr/eqsbe/AOlqDmN43jQ302qaT0b76s+BfuJtTpES9+uNXWfNXd9s/vJcAz1cWj" +
            "JWbY9FZqjSKT91MlurFNDZLyNJUhyPmrm+bYiFpoVm3jR1RiW46BWru6+EhGF/lCkYYpOPhRplmvLsRosqtUdNgShIfRZ3dH" +
            "Cz41X6PASJUwioncEmITv02gxsrm1HBffqm9WQdJ1cEhembSxFfFoLZ/jNodEdNEcwBzVHurtIeQYHYWupQQOZ4QqlGQrcUX" +
            "VvEGYYLrLzEYsKRNoWpmFTiQ2s+q000mDwltli3YiByEQAJHq5SilcO4aug+AmX+St3I5aLKRHErsE4Bq6kwmOFfZQyElyqF" +
            "Yz5fpbChih7zAowtWBBCy+S0tVE5WkYwphm9xDZ1rRNq4iqdx+FUHhL66i6yBWTbfd830Bny3fUFPH5hvHtjv8n5nvIOUf4U" +
            "4ckJIjyxys+5bDR72aUUrwEYRUkFt6fQHBoMdAaue3x+lMO8Q3WG+m7YgADVq6iqsBZJkitPTMtTpDnSkoCW0mY/IL1g37IA" +
            "yGuQaWynmhmhjk5q1haNEBcbP4gM9wPBvwWuDwaUg9zgiTWyYvU6nQeJ8yjqgh4qhdcoJbTSBpldOUXBdz5tIaFLjQLmjLxH" +
            "l/1q3qaWTuisKkKrhqNlohbyjMUrxQnrREzsy8ZPhS9QP28mSHJPEESwpZc3HumTI3JxR73/1dnvW/NGfMDJJAuTp/GgEvLU" +
            "6SdGeetbKovYJSeTwk4TeFQdLpGxqUIIOxn5LcrI1oQXBUwaKaIu3MY+zJxuFpLDVDGr2w0YtTE2rHxA3e4kqCdWUjfjatqU" +
            "jPAqFEWeXdgSqunnpXmYX04NIGiLuWp0SZg9VyhcuLuukheZWH2CB1yp1GLisR0aF1Vez6FANN9sVRjyOEPlEG0rjNyzSnmN" +
            "rjestpbVcGUqDtU2iqqKtZ6xBF9jWdOxFCLMrfia6CSj74wjUhjvpmiWL/fQHprjdq89L0tFoeodMQAmOe/SsIDj96k1QVXg" +
            "URQi/VhwkKoWLanxM7oSJrkQZ07q6KoOilm2xd5wsP19KivqO9ifIipTWbDtoF6lqm6QB2hpNkfcn2SRwLEIR2JGCUUNLckc" +
            "ZJ7injb4pZzwKkrA6WnMKJepF/pmR3uUZj/VXi/quVd0O3e4avZ0xl/qL8ZZZHRyZodGEYszdOWEmm3loWoGJK1FSbn/TCs+" +
            "pPmIwpbxdo8mIrGlQkj2BKHqzEK7leKIsf1UW9mEefCooXUQyySjLHP9aK5eyw66T7OmM7tbbiiP7vsj9dtr88RHc0Z+iuf/" +
            "oC1kAKHsw57q7I7QZaJ6lYBCn+C1kDG1bpcTDnNDYQ78pvN8myHnhjlzgJxCpmoEiS4ekcpiZoefL61MPe6aN3l828Cyp+PS" +
            "yBv1O6glg0QGeirNKIx6ue54V1y3icGmSDDoD7su88zcFRcO3NTk993+YC1ySOROMNQfdnn4cdOXX1kfnT95QuJ/zFKxqSk4" +
            "GBkYjAhF3UXH4U/mwV33lb+5+j2+ACENJcmFfG25q04lZEvLLznDUqVnCUJc/y8CB7YkuCWiGodmDjg1ntFOzVfWfTHJuqdk" +
            "jSjxalgrxJA77DDu/CkcDDjkdLLeMgTPxrPC+TWhhuYRKzYIqq9koU5yDggcPwht7VAvbrNCT1EW1L0vbGprR+JP3QRwkg5K" +
            "JcW0HtumGdyV9Wq2qBrkcWtGFDXngO9H8wvZy/IQXqt7BpI8ZcaeXxt3N21IDUY6TpVMhGmorLNHUkERCDv0YCDoo4sCc/5t" +
            "whYwrW5qqlvCQ81IFmryQRnXr8oCGuz9G74Rp6ZkGs7zAvNg9PMF50XraY32h++x+hrMPkDN+Jd4Opanyu56A7XR2MumsyoX" +
            "u8ImKS5jrRPKoe+9wT4vHtiavFJnvnWHPMOITv1ZhP2+YAPUZg7IQDbmrMdsByQ82tGp3lO2Qn4LgBydrGYPeYZAdbPNNb8n" +
            "NniUA2HTcdp+1E8X/vNrcyweC2r6phkDdXD+6wkeLcCKes2W1/Wxg0qh6LhsjinSJWDqivMyQ3xK6vgq1PT2BNX4pQ2kqXpt" +
            "U35LP9dLi5YcKcmpb7V9CGTE52Q6RVBqhQIVjJTiq/ZmFnBRDc9T1KtGo1AidWPUn3lQyJqMwzn4ObKCuIgfzX14QopaPdac" +
            "vNxdgMfVFl9So3NWkKBUS1ONS3xbKtwhDzRIc/wAE+pms1fQwEp62B7/I8aUBKpbczzAyWKhKQIVYPl2EHnIvEeM7erbqcrh" +
            "OGRNXsB7s5DNyQ11dV2LxUJdbVJePL2zGtSh7GiyKeqGEqmaOhqWhYKaOlSwN74it8dlcs7+icc6U6MwNzKDiWmI2aHNHFoD" +
            "5tS90Ob2OH9xUhjiR+xFta/8JzipNwg1lPc5OXOYTibq/xwH0tczBMgJBuAtQE3+dQOgZ0f9MQ7IrT9Rpd8CjSHlxvVZAvo8" +
            "ME/zMDOvzMS1vEpXrjMHNG6eTPC1KEKzLXgsMMY3ZZwglRwdIZzw+DkhtVKZfCk3pI1PkyEml+mr0pKDipTMGgRPIBX1mbrf" +
            "JWdUZpCS8XlUrqxICuXHhEYodypm2bbkxhJdmTKzS4/qpWGAaDLG6UNbfk7WmVuy7nOt2wPGbKSRPOFHBiIwDtLhP0Nn2taw" +
            "sR1njGa2aGnyIKGtFdSwMN0ZP43ZfzX1+8g0Y018QDwx8kMEo+14RS6Co1NUIomeZKxhrqV6LozsZqVA86Xt6q6UKZswMZrg" +
            "pJekClwxU11/pDgcYrxI7XWqo8jEjMmyMg66MX9K4iwMy2Wanq7fjR8SefYbOmeSEShDYXuB+vu0cdgB93vBgXkIADNUymqZ" +
            "LD62X68/Il53ADMyUqcLEHUoGBpf3il0vmQWmACQ+JxfYd/jv/uiYcroNkAvYjuVn+o+iInwJdp7pczPGRlBbDijnMzLoWV7" +
            "Obk5W3flaAFHUlNsJiLHajixQgKqUfER2LY4BwSZsGhZg052sUA+aV7XZExbRPQBGZrp5z/Lgzw59ip4blcrWKPen+ArlA/2" +
            "Z+u2rOyUBZ1ixMiPaXO7fCiHbcPqWi+PMKEusBL68rjJLRQee6MCNPUFxClS3GKwhmeGWM7U8p7M8xwcCKvYUDRyWWpYIH2p" +
            "gbDK8TaqXUJan9OQHdLr4zwbG05qzbnxQZWcdlgeNEV5skLBYnKC2YadktGMm7J0MGgnm7Qmjmrh4X8BUEsHCJOzg01wHAAA" +
            "ujkAAFBLAwQUAAgICAAAACEAAAAAAAAAAAAAAAAAIAAJAGtvdGVyYS5teW1vZC5hc3NldHMvaW1nL2xvZ28uYmluVVQFAAGA" +
            "Nc4S6wzwc+flkuJiZGIGAFBLBwgxW2vEDQAAAAsAAABQSwMEFAAICAgAAAAhAAAAAAAAAAAAAAAAAAgACQBtYWluLkVSQlVU" +
            "BQABgDXOEnNwivdw9fHx53J29PFRcIz393PVMNbkCgjy9AvxUQBLxQc4hjh7cAW5hoQG+SkYcAEAUEsHCPoFdLMyAAAAMwAA" +
            "AFBLAQIUABQACAgIAAAAIQCkDFmjOAAAADcAAAAQAAkAAAAAAAAAAAAAAAAAAABrb3RlcmEtcGFjay5qc29uVVQFAAGANc4S" +
            "UEsBAhQAFAAICAgAAAAhAJOzg01wHAAAujkAAB4ACQAAAAAAAAAAAAAAfwAAAGtvdGVyYS5teW1vZC5hc3NldHMvUkVBRE1F" +
            "LnR4dFVUBQABgDXOElBLAQIUABQACAgIAAAAIQAxW2vEDQAAAAsAAAAgAAkAAAAAAAAAAAAAAEQdAABrb3RlcmEubXltb2Qu" +
            "YXNzZXRzL2ltZy9sb2dvLmJpblVUBQABgDXOElBLAQIUABQACAgIAAAAIQD6BXSzMgAAADMAAAAIAAkAAAAAAAAAAAAAAKgd" +
            "AABtYWluLkVSQlVUBQABgDXOElBLBQYAAAAABAAEADIBAAAZHgAAAAA="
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

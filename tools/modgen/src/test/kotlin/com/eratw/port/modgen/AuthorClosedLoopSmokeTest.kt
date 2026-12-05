package com.eratw.port.modgen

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
 * 4. `PackMod.runCli`（`pack-mod` 真实实现）出包两次 ⇒ 字节完全相同，且**内容**与冻结夹具
 *    [FIXTURE_BASE64] 相同（跨机不比原始字节，见 [assertFixture]；产物含打包器写的包级元数据
 *    `eratw-pack.json`，它不计入摘要的「条目 N（源 X / 资源 Y）」，另有独立摘要行）；
 * 5. 反向：`PACKAGE_ID` 改成空白串（资源目录同步成 `.assets`，即 check-mod 文案要求作者做的
 *    「同步重命名」）⇒ `pack-mod` 退出码 1 拒包，消息点名条目 `.assets` 与判据「来源目录名」。
 *
 * ## 为什么「两段接力」而不是同进程 A/B
 *
 * 第二段（app 侧导入 + 运行期 `ModResourceStore` 读回）在 `:app` 测试源集，
 * `PackMod`/`PackModZip` 是 `internal object` 且 app 未依赖 `:tools:modgen`（`app/build.gradle.kts`
 * 无该依赖），本 lane 授权写面也不含 `tools/modgen/build.gradle.kts`，无法同进程真跑 pack-mod。
 * ⇒ 第一段本文件把真产物字节冻成 [FIXTURE_BASE64] 并断言行间一致，第二段
 * `app/src/test/kotlin/com/eratw/port/android/ModImportAuthorPackEndToEndTest.kt` 内嵌**同一份**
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

    /**
     * 冻结夹具：第二段 app 导入用同一份字节；带刷新旋钮时改走自刷新（见 [FIXTURE_BASE64] KDoc）。
     *
     * 比**包内容**（条目名 + 未压缩字节），不比 zip 原始字节：`ZipEntry.setTimeLocal` 是否落 UT
     * 扩展时间戳（0x5455）由 JDK 实现决定，而落的时候按**系统时区**把本地时间换算成 unix 秒 ⇒
     * 同一份输入在 UTC（CI）与 +08（本机）产出的字节不同、内容相同；压缩流还随 JDK 自带 zlib
     * 版本变。跨机合同是内容，同机合同才是字节（见 [assertSameBytesTwice]）。
     */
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
            "pack-mod 产物**内容**与冻结夹具不一致：骨架模板或打包合同改了？属预期漂移，一条命令重钉：" +
                "给测试 JVM 置位 -Deratw.refreshPackFixture=true（或环境变量 " +
                "ERATW_REFRESH_PACK_FIXTURE=true）后单跑本类，两份源文件的锚点区会被一起重写；" +
                "详见本文件 FIXTURE_BASE64 的 §刷新夹具"

        /**
         * 真 `pack-mod` 产物（zip 字节，Base64）——第二段 app 导入测试内嵌同一份常量。
         * 内容（条目字典序、时间戳 1980-01-01）：`eratw-pack.json`（打包器写的包级元数据，
         * `{"schema":1,"packageId":"eratw.mymod","version":"0.1"}`）+ `main.ERB`（作者源）+
         * `<PACKAGE_ID>.assets/README.txt`（骨架自带，含 `NewModTemplates.assetsReadmeFaces()`
         * 的设置/服务/耗时/日志四面正文）+ `<PACKAGE_ID>.assets/img/logo.bin`（作者资源）。
         *
         * 本夹具冻结 scaffold 全部生成物（含 `<pkg>.assets/README.txt`）的**内容**，任何修改
         * `NewModTemplates` 正文的波次都必须同步刷新它（CA 加根条目、CE 补日志面各撞过一次）。
         * 比对口径见 [assertFixture]：跨机比内容，不比 zip 原始字节（UT 扩展时间戳按系统时区换算、
         * 压缩流随 JDK zlib 版本变，两者都不属于打包合同）。
         *
         * §刷新夹具：夹具常量正文夹在两行锚点注释 `// @eratw-pack-fixture-begin` /
         * `// @eratw-pack-fixture-end` 之间。给测试 JVM 置位刷新旋钮 `-Deratw.refreshPackFixture=true`
         * （或环境变量 `ERATW_REFRESH_PACK_FIXTURE=true`；Gradle 命令行 `-D` 默认不进 fork 的
         * test worker）后单跑本类 ⇒ 跳过夹具比对，把真产物按 96 列重写本文件与 app 侧
         * `ModImportAuthorPackEndToEndTest.kt` 的锚点区（两份逐字节相同），再不带旋钮跑一次确认。
         * 清空常量仍会落盘 `<eratw-android>/build/author-loop-fresh.b64`（手工排障用）。
         */
        // @eratw-pack-fixture-begin
        private const val FIXTURE_BASE64: String =
            "UEsDBBQACAgIAAAAIQAAAAAAAAAAAAAAAAAPAAkAZXJhdHctcGFjay5qc29uVVQFAAGANc4Sq1YqTs5IzU1UsjLUUSpITM5O" +
            "TE/1TFGyUkotSiwp18utzM1PUdJRKkstKs7MzwOKG+gZKtUCAFBLBwhOTLDRNwAAADYAAABQSwMEFAAICAgAAAAhAAAAAAAA" +
            "AAAAAAAAAB0ACQBlcmF0dy5teW1vZC5hc3NldHMvUkVBRE1FLnR4dFVUBQABgDXOEq1bbVNTWbb+nl+xi0/SVxK1e7rmdtlW" +
            "ocRuRkAv0D0zt26VFSFq2pBQSXB0uroqoIEEEgLIe0AI8uYLCSpiSAj8lzb7nJNP8xfus/Y65yQoOnNvTdfUmJycvfba6/VZ" +
            "ay+8IU/kb86+h33B3n8cLlYX0zIZM9491ooTeiYnyzP6erFyNOZwaEuv+AFeEXhZ4L1/HMb/7uv/x2GiUoga797L+LBMT4JK" +
            "v6fnXhO9o42OytwjbWavUn6iTe8bxxm1KqmPP5e5fZk/lLENbW7f2Hom47taoaDF0/riYweWhl2hyAXXRX5Ff5nX9o706RX8" +
            "SOwVX1ZK5UtOTzjsjYRdolIYAyf8qv2zPv1aDsdk7kA+ictCktd/iA7K8prcHBL3gr8Em857Ltz6uucbHDzpqBRS2ptjfXob" +
            "B9W2s3J5DpsJOonnjre1V/wencb/hIy/1JIj2lKGhSEnUvpOolIcF956OSY+RIeM4wkjm9SWViAceTSml9KOnmAg4n0QcYa8" +
            "4eBAqMcbFloyoWcKMn8AQka+hGO4sMVwdXEaRMAWuDI2B7WxQ/3ZoJ6ZN97n5dFjnIKfV46WjXezNif0/tEYTgcVOBxCfLKd" +
            "M9jvDZxp6HQ3t7S7nZEHkYZGIYTLJbC13JkzRrEyox8WtdmRSgnampaZpyIw4PefSsz7wBeOhD8iB2IfE7jt8Ye9p1K4530Y" +
            "PkMs1P8HCjK2XX20bQuGlJsakcU0ZHIqnbDv797TjsVn0mZ2P3csh7H1WMYXIC+ZfmHkCsKSPnTP27PEaf3moEykYGQuuXsE" +
            "H9Bml7TlVahCf17Ucu/ow9ABPricTsHfZTplv6SNb8n4PvjRX23Sq5l5fJDDUzL9HqbikOtbcjcthxfIHpSm5fgKTl6NTmCN" +
            "TB5UYySF5kBvKOjrhcGPajNp7fEKW5pMzfDRyCr2Y8bxiPhGtPsuwx7gevCI2vPz39IPtKWW2dNLwzinkd+pHCSMrUHbYEV7" +
            "sLfTFG5XJBjyCnKFay3BHlro0BJPFM1xeTijPRmH91UXJsBdny/Q3O/DpjKdr0YTpKxqad7IrdP2uaPqXAFihJzl0jbcDA5v" +
            "HD3SZncpmDR5+n3CeFSWoxll3NNYQk67lNHmtngb41mMjj23r0ELz3a1+XHbJZe2HRc7PH3eSy3eHr8HfugLBmBcEcU2qNc/" +
            "FjL3VKaHqiNJOboqJ8sQMj8RzL74XlzsuITTdIhL4pzAZohhjj5PwHfbG44IssP4rujsvtDe3NF61d3V7fpWyIN9qI4IqHNA" +
            "+2xv+tIgSHwv6s6frBS39MRzNkyIEMfTE3EKnyN7yuOV437E85kbzVeuNf/gvtnaclbc94bCeAiyP7s7u1qvd5ytcf5to/gV" +
            "UtkUvzkccqQILUFeciIpo4eVw1Vhh+WmJotXPiu459AsYwjWu1oqpyTHZKvTOcVZBhqAGcI+WCEOWAl+d5psiEp5nOJgh+Ag" +
            "DcurPjnSxqaMchlbaOkJZJIP0WR1KUoRLbNHqvf093+IptiKe+56TfbI7fZWwAjEVF1eq46ktdENh7uz83onuVX+oPpyHlvJ" +
            "8hN4pPiIDdpdmQfWiD83d3Zg8+raY31mgdzr7QxZVny9Or3AAfYcXJ4jOJODNpAAKBmMbihrrxQS8BD4l5aNg9T98+fIsNmM" +
            "RTDQFvT0CrImtaeK2FHtVVYvLVTLE+K/f3S5O1x/aoYJJLTsMzg1CJEo2dVgzPB3lQthIHo5h52M7ahMz1pvnojj4UjIF7gT" +
            "dvYq20DEq8s5zjshrzeCnxvOir/fhS00VMqrcqOMr14yloYfvX5/EN9+8dC3D4NPPgw9+TD48sNg9sNgvqHxlG2Ctz+zgxVd" +
            "waaSmcm1dTht6YWpARgfHq6+R7xVVpRUcs2cstddT/jzm2Ev6IRsaj4vJzaZOKKZkd8A2VOo+T2BOwNI25/klk8STR3/+uog" +
            "4Zm7MAhIzAVBkaJPZIg6lVv6ztRrVh7HqtlSvQUglFWXnyJFkJdNPBYXvxd/OH9BcCJgt8IROPlwBsBPWj7lYut33XQ5XU0E" +
            "T6ozx7K4Seu//eZjZ4FXBW+7IEKBuFopDlfKwzaI0d5khWkv8DQ4B7ar8wxttKwcouZqcvd1dXkBgZvVJQdH9OIaeyiCSuZI" +
            "T4wgSuh7q7T6XU6+HjoR8c03OL4drGjTRzZwJBEAefn6oJmw65YnEPCGnP2BO+yIBDhXB8mT0qb5UGjemSMfUBHxJ18rrTzT" +
            "8AkBWLXHH+mGBZBpM2Bl1pibhsY6lbd0tQn97SxothNNt9/b5w1EnEzbghSUTYjWp1s1nrAf7enjanRVLmyTDCbI9+XGnLaa" +
            "rb5IOmzAQRHmee0z7EGbzmvJQW31UB6m8QTwF0eX66+NvQ0ytNxxpVDSCm+0lSf2wbT4rEytVsopLTuMfGPkdk0VkpIqWLT3" +
            "XAEJtRZmIC77In2e/queHiTwh+YW0MCNjh+w459uuOmfP3tv3aDoJwsF5H8Qh7yYKzZNWSoauZxxdADrq2EIGHD/A9qsZoRg" +
            "gE9ta45ym6V4Pjo7r5Xq4jXx0Dkorit1k3TezggV7E2rs3GJ9nZbDifJjJRaxX+ISnG9UpyqZg8gB5xAMAyAYq3sHwy4A55b" +
            "fq+ZW2uhYsAH/HgHANYb+n+bFTKv50GXr9d744FQft34mQ3wJARFIG2fDHKwvAFQue8L+8AjaPwqIr6ee1eCA4EIwY828Vst" +
            "o9tnpXP5Pbe8/mvehyggRuTEJIfH+lSl4m0coFXbWUMdZAxOmzVXOg9BWemMlGztruXTCFvayoaRX9PHdzUcM3qovL668ra6" +
            "NqmS33mF6tT3L/m4Z6DXF3RF7sK3nME7/9TDM9UX29rTfaoW1RNQpFCL84Wd3T+62903m39qab1OcdBSqEA9BbOlgHU4A3vX" +
            "l1aM3Uf4cFLNihFnv9/z8MzH1M4KfzDYD6FHQgNeKCHoH1BOf875x9ucdOgHPGCfku/fyPScPjH8CfVwJNj/5UzzmeRzMATf" +
            "I8G8yWpLCZxYmwIUX5G5BAogC2L83C704rG+PWYdL87wix+Sk3K4GB0V/SFvP+K8KxzxhBAxki8ork+My/Que1J9RLJrBjg1" +
            "VwvC5ZDLaSqYF7aFS9UYKMindkgZC9vG2kvEH5YvF7T11R1BYGOiXBeSNBPJp/TVWS7sCfbkjuT6CKWXlbcAB3RWmOOjsja3" +
            "CoMgW2NDwDJuRLDTWfa3CMholuavXnGWNd5PCtKuQOrVH1OMMRlCbMALy1mLJeN4gQLQxqReRN0Vo0S4kNKLW8wkfgIiNPJ5" +
            "MOmAKOstHOcHOD5h4UDUE6lTjJyErbIA4hXyKGyS5feZYKk4P9PgdDqRVsDRV1/ZWRgflSf8m8IoHaveW8gA0vP4ig/a2KE2" +
            "vlEDArX8H5c5FLF57ZDwN/swoLuRe26MvNCeRfVMHlKtFF7wllgIybGVEtSOT9inUVFcAVx8B91+b0hJIuyNEMYLK+AAW/9C" +
            "FWcVYDbUZv0TS0w4+w5cydFt1D0otiEQco3oIQA2AcfkYOUgJpOz2IWNsHK0ReHEeL8td+YB4CgN4/PraOV4GbVCrX8DjI7A" +
            "OJZCSOQGzWfyTIvH53/YjehdK+N8gUgXn5CDT5e7u7u144ebP934obO5xX3zyo/NHVfcZ4HPbnsG/JRl/nCu7awIAb2qQNTm" +
            "dJ4/d66NssqtYND/RVrujubLbe6WemIUvmgtkkzfqWs7r7e13Wy/3nKCBfWG/cvNzuaOluvtZ0WPJ9Dr6/VEvGG840dau377" +
            "DAy3kTYA7D6Vfrf7L931pBsaTun1UCpaesVKJMcqr50oeUwLcUKWXxJiPcKz6w8CXq9L8ukYhaFXmzpqTjL0zGn0ScDqQFhE" +
            "dYT9maRH2lYPHDUzNoM2AHtsQ6afQeVmglUWxhapTRMwUSgdCJ+sJ0P9Q6S56KF++ASWR2U38h11DJJU2sQXsMYSxji8rTqS" +
            "QgGtoTCdRkUc5wbMUkqOZtmVYLSqG3stGPH7AoJ/4gp1UhYeabMHVsWierFPKbMnh6jbOk5sW/IZpbptP27sHWAFuWJ7ncMh" +
            "UXp6m28DxJh1GFgTt32B3o/rU2/ovo/6cf0Dt2Aid8+0P/xzMOTv7eLn330Hvw6Hnb947nvOogzo95+1l9p9VrKn+x6/MGnB" +
            "aj6hTjt/gbRZnUI/lWKRpXCi5Qcj41Nz1YU4QiHMkhZFvfVFOiM/mdtXJ4X0UKgtIM3pQ9SSlOmkelmh5FQBKqKQmksYz2KM" +
            "47GfVlqUqbfa1Hp1OsrUVBg+Na1Dr7b4KQ4fzVE0ytNXKJ76VJPbQMDA4YSDUTssJVjVHM+VWRjRObBrmkW+hBQI64Rd3T//" +
            "taDu/PACgh7htfl8pbxkRGPq1YRZMxBTfqi852EP0JVLAVH8czcYpH+891EkCZlBufsCEkBxi6iIz8r2OPCiJDH2NqkiVsSx" +
            "ETI7XqRf379GkKwUFsEwbN3IbuBllUtP2E/E1wdfdIY9MA0vN4ZJkcmEiAQjHn+HJxAMC6Rt1QnOsAPioCiVWcGosowsISRE" +
            "AG5WkT+NZk62jc1dUOp5IyZso10KMSrSlHkzTdAhTZRfyyeg89LsJX6GVk8w1HumwTMQuRsMAdxTZgDy7we4DxDXjZ+GvcQY" +
            "ywz2p7+a/pRmn9cTHqAmz6dEqSboDXYF+7yRuxR0G8VvDCipBIhyMIHCgfxZMw6HXlK3EGsL1akVxVG3D1gX/q962wA0L2GG" +
            "srhJteARtXYFoW0y7nBPsN9L9au+QCZOaPH8hT+aDQx6sMcEw6aHUFIFtgQrgpdSIyO+Ky784VuBsEFNP34OP1CQBcitrM9s" +
            "cGtYXxqjvrCyGIJ/1J0mXXDYm9uQx3Ns35aw/ABe3hBBTmV02vgUChiFUpMM606tehzctIH5naSDLHM7aAEyl/ibJxSoffOG" +
            "QsEQf6V0OBD2NhKm5u5dHlVTiVqPgIzvoNNRsEk3WSdKMuI8CVOS2aeEKNVxiMT0SqW4JW5wCGxTnCDQJojJ5ayehUnOYmF1" +
            "/g00ap5TrZXx93p8GNH5To8nopDcrBZbY3xjulaTAvrLWav9f+7cObv5tKjFX2izO5VCkdqodT8hcnyIJlF1nuE3GlWPNqnO" +
            "TN12c93BGClUoUcKbLQZ2wkimTYIKB33hS/7PYF7MNBKYRogn8XGAIlBZqWwJg8fma2m1CoBrpnd6toybNGiaQYaU1MQTBQB" +
            "mtml13eeqa5j0tgfrS5MEEfqCZNXtzAvUJlwMSBjj+TkqLGz6SAvBIM4JouyXj54kRRIdxrIyeN6aYdThmV/Jjgm1JJNkhQS" +
            "KRSH2uikjO+LDlquyq2U1TTTEtFKacPcZ3OQsTHtDBUfZyEpIGQynd1JfABJlrZ588eVcDBwNUQtKZdgMIpgB4clLFx+gg9G" +
            "foYuZVLKT76j+xTgNMI18LJd1FN8F1GNTpAMuCNbngG3dIpZ1ftUfmd1cFWzH4yuE+hl61RAn8wRKB8b2jeZdz2hXm+AbfZM" +
            "I9cj2Eqm6dYNydu0bZKriy3MjDlUTMjhFG8v6tzQHYiEfN4w996LUwhf7PG+WhMlbHdWfkR2outkVSZ+sQEkKKiduAiqLytU" +
            "TFD9FT1TqJRT1anncgfGlCRRxeJWt2Lc6kAtfq4e4eWq3rSaVokU50GzhW1RMAsE60x0kjN1jaIbdz1hr/NGp7vxX20n1O6o" +
            "FD/MibZVrkstn5XhZ3b+ldN/06UTG53SjyMktU4dkrqtOVPSf3XEO71h1ALOK9c7AOJ/cv8fOyb2MqrJs0m4Q2tHN2rcn250" +
            "Q787CI941Om+0dZ8Be+kJ6BSsPAb5b9Juypg7tRN70u+qsL/Q050F7BUVH2LpNlrm99HMmVbsJcr78ywA2rT+5TbWk+q8QpL" +
            "23HSaFt7saXqxhK48oTueCNhfOoP+fo8oYfd6gF9J+nj35C33+/p8faywMz+jeIc6McB7UAWLa3ddOP1+/CUwAP1b3tzq/ng" +
            "ele3+kD1Upu73d3RbUMzgqCDi9rcoPGeojRHJhIIqoxyThvbRICn2qn0RM/N4aGWOdZSa+yzDrUDRb31WbokV+/wFTKEBjPn" +
            "7hRxq5ySvIyYMz0KKX4vb+SyQLSkMEJZX27cmnFgzOydKyrEm6XESqlk10L/njCgCMIekDtM1W+Vq4/KFAYQiT91/NOcfZJB" +
            "qHkNtkXICYUcBdTSpMwt2qZW6xX8ErzF9W1Lc2vbX292t165dpZQd+hhi+ch1dzn2xr/NSfhfMk9N6iW4xJ2IFfmLX68fv3a" +
            "ze7mzh/cKM/JYm2Xv9r6F35yvZ9vnmGewZAv8pAYONdoInJbLPXgHQdAFU2l2UfHoDDi+kolLnCjpCu+chFkPY17EpAVR2xV" +
            "1G2jCpFa8DrT4P4Zpn21tbOrG7DMTb9eHui55404O653tje30e7q6ceR57c6oiSaOpofC8kZgDV9KikiTc8syiDmCwx4T1BW" +
            "7hx2hgduhXtCvlveM5cHfH68xnRamv96swt78A6WoOY2jKMDfSappPRvvrL4F24o1OkRL3662dZ82d32z68nwDMVxSMlZtj0" +
            "VuqQIpP3URm6vkV9kvIU1SDI+Ssb5uSIetEs2cYOqb62HAOFdnXhsYwu8LUizVNw8KNMs1adj9FsV6nosCUID6PP7o4WfGq+" +
            "QoGRymBUErlFxCZeTaDGyubUd196pb1dA0nVyCF6ZtLEV8WgtneEwh0R04RyQHJUeKu0h5BgthU6lRA5nhCqUXitxRdW8QZh" +
            "gosvMRCwpE2hanoFIJC60KrhTSYPCW2ULcyIHIRAAkerlKKVg7jq6z4GZf5KTcmlospEcSuwTgKrqTCY4V9lDIQXK4UjPl+l" +
            "sK4qHvMajC1YEELL5LTVETlSRjCmKb3EFjWvE2roKp3H4VQeEvrKDrIFZNt1z9d/PeS74wt4/MJ4/9Zeyfme8g5R/hzhiXEi" +
            "PL7Cz7lmNFvapRS/AzCKegpuT6E5NBC4Hrjq8flRC/MO1Wlqv2EDAlSvo6q8WiBJLj81LU+R5khLAlpMm82A9Lx92QIUr0Gm" +
            "se1qZpjaOakZWzRCnG/8KDLcCwT/Frg6EFAOco2H1siK1XI6DxLnYdQFPVQKb1BHaKV1MrtyioLvXNpCQhcaBcwZeY+u/NXI" +
            "TS2d0FlVhFZ9R8tELeQZi1eK49aJmNjXjZ8LX6B+1kyQ5J4giGBLi9cf6xPDcmFbrf/m9PXWyBEfcCLJwuSBPKiEPHXqqVHe" +
            "/J5qInbJiaSw0wQeVYdKZGyqCsJORn6TMrI15EUBk6aKqAW3vgczpwuG5BCVy+qSA0ZtjA4pH1CXPAlqiJXU/biaNyUjvAxF" +
            "kWcXNoVq+3lpJObBiTEEbSFXjS4Ks/UKhQt352XyIhOrj/OIK9VZTDy2TQOjyus5FIjmG60KQx5lqByibYWRe14pr9Ith9XT" +
            "svquTMWhekZRVa7WM5bg2yxrPpZChLkV3xYdZ/TtMUQK4/0kjfPlHtlzc9z1tSdmqSJUjSMGwCTnHRoZcPw+uSqoBDyMQqSf" +
            "Cg5S1aIlNYFGN8MkF+LMSY1d1T4xy7bYWw62v09mRX0j+3NEZSoLth3UqFTVDfIAvZrNEffHWSRwvIQjMaOEogYXZQ4yT3Fr" +
            "G/xSTngdJeD0LGaUy9QIfbutPU6zn2pvFvTca7qkO1gxGzpjr/SXYywyOjmzQ9OIxWm6eULNtvxIdQKS1ktJufdcKz6iKYnC" +
            "pvFul4YisaVCSPYQoWrLQruV4rCx9Uxb3oB58LShdRDLJKMsc/1wtl7LDrpWswY0u1quKY/u/SO13WsTxYezRn6SRwChLWQA" +
            "oezDHuzsitCdolpKQKFX8LuQMfVtlxIOc0Nhzvym83ypIWeHOHOAnEKmahCJ7h+RymJmo5/vrkw97pgXenzpwLKn49LUGzU7" +
            "qB+DRAZ6Ks0ojHqx7niXXLeIwaZIMOgPuy7y2NwlFw7c1OT33froXeSQyO1gqC/s8vDjpq+/sT46f/GExP+YpWJTU3Ag0j8Q" +
            "EYq6i47Dn8yDu+4pf3P1eXwBQhpKkvP52uuuOpWQLS294gxLlZ4lCHH1vwgc2JLglojqGpo5oH5Io50ar6z6YpJVT7kaQeL1" +
            "kFaIIXXYUdz5SzgYcMipZL1hCB6OZ33zMqGm5hEq1gmpL2ehTfINyBs/CG31QC9usT5PUBbUuS9saKuH4k9dhG+SDsokxbQe" +
            "26Ip3OW1araomuNxa0oUJWe/72fzC5nL0iCW1T0DSR41Y8evzbubJqRGIx0nKiaCNFTV2UOpoAiAHXrYH/TRJYE5BDduy5fe" +
            "bmqqe4XHmpEr1PyDsq1flQE02Ps3fCfqR2UazvLv5rno13PO89bTGumPlrHyGswmQM3yF3k6lgfL7ngDtdHYi6anKv+6xPYo" +
            "LuJdJ1RD33uCvV48sPV4qc526474qQWd+KMIe7lg49Om98k61metx2wEJDna0KnWKUMhnwU4jk5Uswc8RqDa2OY7vyfWeZoD" +
            "IdNx0njUT+f+81tzKh4v1JRNYwbq3Py3EzxdgDfq1Vpe00f3K4Wi46I5qEj3gKlLzosM7ymh46tQw9vjVN+X1pGi6lVNuS39" +
            "Qi8tWGKkBKe+1fYhgBGflekUwahlClKwUIqt2tsZQEU1O08RrxqNQofUiVF/5EHhaiIOz+DnyAjiPH409+EhKWrzWGPycmce" +
            "7lZ7+YIanrMCBKVZmmtc5AtT4Q55oEEa4weQUJebPYJmVtJD9gAgMaYkUN2c5RFOFgsNEqjgyteCyEHmBWJsR99KVQ7GIGty" +
            "Ad6bhWwOb6jb61ocFupOk3LiyZ3VrA5lRpNNUTeWSJXU4ZAsFNTcoYK88WW5NSaTs/ZPPNiZGoG5kRmMT0HMDm36wJovp86F" +
            "NrvLuYsTwiA/YieqfeU/wEm9RZyhnM+JmUN0MlH/xziQvp4hME4QAKsAM/nXdQCebfWnOCC39lSVffM0iZQb02cI5PO8PI3E" +
            "TL82k9bSCt21Tu/TtHkywfehiMu24PGCMbYh4wSn5MgwYYQnLwillcrkS7lBbWyKDDG5RF+VlhxUoGRWIXgCqKjN1MUuOaMy" +
            "g5SMz6FqZUVSHD8iJEJ5UzHLtiXXF+mulJldfFwvDQNEkzHOHdrSC7LO3KJ1kWtdGzBeI43kCTsyCIFxkA7/GTLTNoeMrTjj" +
            "M7M9S8MHCW21oMaF6bL4Wcz+m6nfh6cYZ+ID4omRHyQIbccrchEcnaISSfQ4Y81zLdZzYWQ3KgWaMG1Xl6RM2YSI0QRnvCRV" +
            "34qZ6tpjxeEgY0VqrVMNRSZmTJSVcdBV+TMSZ2FILtH8dP1u/JDIs9/QOZOMPhkG2y+ov04bgx1wrxccmIcAKEOVrF6TxSf2" +
            "8vojYrkDeJFROl1+qEPB0PjWTiHzRbO4BHjE5/wy+x7/2RfNU0a3AHgR26n0VBdBTIRvzz4oZX7JyAhewxnlRF4OLtmvk5uz" +
            "dVcO53EkNchmonG8DSdWMEA1KT4B2hbnwB/jFi1r1skuFMgnzauajGmLiD4gQ0P9/Ed5kCfHXgXN7UoF76j143x98tH+bN2W" +
            "lZ2woBOMGPlRbXaHD+WwbVjd5+URJtTlVUJfGjO5hcJjb1WApp6AOEGK2wvW/Mwgy5na3RN5HoUDYRUbikYuS80KpC81E1Y5" +
            "2kKlSzDrSxqyQ3p9nGdjw0mtUTc+qJLTNsuDBimPlylYTIwz27BTMpoxU5YOBuxkk9bQUS08/C9QSwcIpdqARm8cAAC3OQAA" +
            "UEsDBBQACAgIAAAAIQAAAAAAAAAAAAAAAAAfAAkAZXJhdHcubXltb2QuYXNzZXRzL2ltZy9sb2dvLmJpblVUBQABgDXOEusM" +
            "8HPn5ZLiYmRiBgBQSwcIMVtrxA0AAAALAAAAUEsDBBQACAgIAAAAIQAAAAAAAAAAAAAAAAAIAAkAbWFpbi5FUkJVVAUAAYA1" +
            "zhJzcIr3cPXx8edydvTxUXCM9/dz1TDW5AoI8vQL8VEAS8UHOIY4e3AFuYaEBvkpGHABAFBLBwj6BXSzMgAAADMAAABQSwEC" +
            "FAAUAAgICAAAACEATkyw0TcAAAA2AAAADwAJAAAAAAAAAAAAAAAAAAAAZXJhdHctcGFjay5qc29uVVQFAAGANc4SUEsBAhQA" +
            "FAAICAgAAAAhAKXagEZvHAAAtzkAAB0ACQAAAAAAAAAAAAAAfQAAAGVyYXR3Lm15bW9kLmFzc2V0cy9SRUFETUUudHh0VVQF" +
            "AAGANc4SUEsBAhQAFAAICAgAAAAhADFba8QNAAAACwAAAB8ACQAAAAAAAAAAAAAAQB0AAGVyYXR3Lm15bW9kLmFzc2V0cy9p" +
            "bWcvbG9nby5iaW5VVAUAAYA1zhJQSwECFAAUAAgICAAAACEA+gV0szIAAAAzAAAACAAJAAAAAAAAAAAAAACjHQAAbWFpbi5F" +
            "UkJVVAUAAYA1zhJQSwUGAAAAAAQABAAvAQAAFB4AAAAA"
        // @eratw-pack-fixture-end

        /** 刷新旋钮的系统属性名（`-Deratw.refreshPackFixture=true`）。 */
        private const val REFRESH_FLAG = "eratw.refreshPackFixture"

        /** 刷新旋钮的等价环境变量名（Gradle 命令行 `-D` 默认不进 fork 的 test worker）。 */
        private const val REFRESH_ENV = "ERATW_REFRESH_PACK_FIXTURE"

        /** 夹具常量区起始锚点行（含行首缩进与换行：KDoc 散文里的同名字样不会被误认）。 */
        private const val FIXTURE_ANCHOR_LINE_BEGIN = "\n        // @eratw-pack-fixture-begin\n"

        /** 夹具常量区结束锚点行，形式同 [FIXTURE_ANCHOR_LINE_BEGIN]。 */
        private const val FIXTURE_ANCHOR_LINE_END = "\n        // @eratw-pack-fixture-end\n"

        /** 重写夹具常量的每行 Base64 字符数（`"…" +` 拼接线口径）。 */
        private const val FIXTURE_BASE64_LINE_WIDTH = 96

        /** 本文件里夹具常量区所在源文件（相对 `<worktree>/eratw-android`）。 */
        private const val MODGEN_FIXTURE_SOURCE =
            "tools/modgen/src/test/kotlin/com/eratw/port/modgen/AuthorClosedLoopSmokeTest.kt"

        /** app 侧同一份夹具常量区所在源文件（相对 `<worktree>/eratw-android`）。 */
        private const val APP_FIXTURE_SOURCE =
            "app/src/test/kotlin/com/eratw/port/android/ModImportAuthorPackEndToEndTest.kt"

        /**
         * 刷新旋钮：JVM 见到 `-Deratw.refreshPackFixture=true`（系统属性优先）或
         * `ERATW_REFRESH_PACK_FIXTURE=true`（环境变量等价入口）时置位；缺省不置位。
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

// R9-A 装载序数据资产生成器（一次性起 JVM；Rust 构建期/运行期不依赖 JVM）。
//
// 职责：
//   1. 调【真实 Kotlin 实现】com.kotera.port.core.frontend.LabelTable.Companion
//      的 loadOrder(Path, SymbolConfig) / erhOrder(Path, SymbolConfig)
//      （Symbols.kt:725 / :742；默认 SymbolConfig = sortFilenames=true, collator=JA_JP），
//      把相对路径序原样冻结到 data/load-order-erb.txt / load-order-erh.txt。
//   2. 用同一 ja-JP TERTIARY Collator 为每个出现过的文件名/目录名生成
//      CollationKey.toByteArray() 的 hex，写 data/ja-jp-collation-keys.tsv。
//   3. 【实证】键字节序（无符号字节字典序）给出的全序 == Kotlin 直接 collator.compare 全序：
//      对语料每个目录层的全部直接子项逐一比较，并对去重名字全集再比一次；任一不一致即非零退出。
//   4. 写 data/load-order-manifest.json：比对键集合哈希 + collator 配置 + JDK 版本 +
//      语料文件集哈希 + 各产物哈希。
//
// 用法（由 gen/dump-load-order.ps1 包装）：
//   java -cp "<installDist>/lib/*" LoadOrderDump <corpusRoot> <outDir>
//
// 本程序只读语料与 installDist jar，不写语料、不跑 gradle、不修改 core-vm。

import com.kotera.port.core.frontend.LabelTable;
import com.kotera.port.core.frontend.SymbolConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

public final class LoadOrderDump {

    static final String SCHEMA = "r9-a-load-order-manifest-v1";

    /** 与 Kotlin nameComparator(JA_JP) 完全同配置：Locale.JAPANESE + TERTIARY。 */
    static final Collator COLLATOR = Collator.getInstance(Locale.JAPANESE);
    static {
        COLLATOR.setStrength(Collator.TERTIARY);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: LoadOrderDump <corpusRoot> <outDir>");
            System.exit(2);
        }
        Path root = Paths.get(args[0]).toAbsolutePath().normalize();
        Path outDir = Paths.get(args[1]);
        if (!Files.isDirectory(root)) {
            System.err.println("corpus root not a directory: " + root);
            System.exit(2);
        }
        Files.createDirectories(outDir);

        // ---- 1) 真实 Kotlin 参照序（默认配置：JA_JP + sortFilenames=true）----
        SymbolConfig cfg = new SymbolConfig();
        List<Path> erb = LabelTable.Companion.loadOrder(root, cfg);
        List<Path> erh = LabelTable.Companion.erhOrder(root, cfg);

        List<String> erbRel = toRel(root, erb);
        List<String> erhRel = toRel(root, erh);
        Files.write(outDir.resolve("load-order-erb.txt"), joinLf(erbRel).getBytes(StandardCharsets.UTF_8));
        Files.write(outDir.resolve("load-order-erh.txt"), joinLf(erhRel).getBytes(StandardCharsets.UTF_8));

        // ---- 2) 收集全部条目名（文件 + 目录），生成 collation key 表 ----
        Map<String, String> keyTable = new TreeMap<>();
        List<Path> allEntries = new ArrayList<>();
        List<Path> allFiles = new ArrayList<>();
        List<Path> allDirs = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.forEach(p -> {
                if (p.equals(root)) return;
                allEntries.add(p);
                if (Files.isDirectory(p)) allDirs.add(p);
                else if (Files.isRegularFile(p)) allFiles.add(p);
            });
        }
        for (Path p : allEntries) {
            String name = p.getFileName().toString();
            byte[] key = COLLATOR.getCollationKey(name).toByteArray();
            keyTable.putIfAbsent(name, HexFormat.of().formatHex(key));
        }
        StringBuilder tsv = new StringBuilder();
        for (Map.Entry<String, String> e : keyTable.entrySet()) {
            // 文件名不含 tab/换行（Windows 文件系统约束）；仍做防御性转义。
            tsv.append(e.getKey().replace("\t", "\\t").replace("\n", "\\n")).append('\t').append(e.getValue()).append('\n');
        }
        Files.write(outDir.resolve("ja-jp-collation-keys.tsv"), tsv.toString().getBytes(StandardCharsets.UTF_8));

        // ---- 3) 实证：key 字节序 == collator.compare 全序 ----
        long checkedNames = 0;
        long checkedDirs = 0;
        boolean equiv = true;
        String firstMismatch = null;
        // 3a) 每个目录层的直接子项（getFiles 同层排序口径：文件/目录分别排，比较器相同；
        //     这里对合并名字集做超集校验，合并序一致则各子集序必一致）。
        for (Path d : allDirs) {
            List<String> names = new ArrayList<>();
            try (Stream<Path> ls = Files.list(d)) {
                ls.forEach(p -> names.add(p.getFileName().toString()));
            }
            checkedDirs++;
            if (names.size() < 2) continue;
            List<String> byCompare = new ArrayList<>(names);
            byCompare.sort(COLLATOR::compare);
            List<String> byKey = new ArrayList<>(names);
            byKey.sort(LoadOrderDump::compareKeyBytes);
            checkedNames += names.size();
            if (!byCompare.equals(byKey)) {
                equiv = false;
                firstMismatch = "dir=" + root.relativize(d)
                        + " compare=" + byCompare.subList(0, Math.min(5, byCompare.size()))
                        + " key=" + byKey.subList(0, Math.min(5, byKey.size()));
                break;
            }
        }
        // 3b) 去重名字全集再比一次（覆盖跨目录同名键）。
        List<String> distinctNames = new ArrayList<>(keyTable.keySet());
        List<String> globalCompare = new ArrayList<>(distinctNames);
        globalCompare.sort(COLLATOR::compare);
        List<String> globalKey = new ArrayList<>(distinctNames);
        globalKey.sort(LoadOrderDump::compareKeyBytes);
        boolean globalEquiv = globalCompare.equals(globalKey);
        if (!globalEquiv && firstMismatch == null) {
            equiv = false;
            firstMismatch = "global distinct names";
        }

        // ---- 4) 哈希清单 ----
        String erbSha = sha256(joinLf(erbRel));
        String erhSha = sha256(joinLf(erhRel));
        String erbTxtSha = sha256File(outDir.resolve("load-order-erb.txt"));
        String erhTxtSha = sha256File(outDir.resolve("load-order-erh.txt"));
        String keyTxtSha = sha256File(outDir.resolve("ja-jp-collation-keys.tsv"));

        // 比对键集合（去重名字，按 Java UTF-16 序，\n 连接）
        String nameSetCanonical = String.join("\n", distinctNames);
        String nameSetSha = sha256(nameSetCanonical);
        // 语料全部文件相对路径集
        List<String> allFileRel = toRel(root, allFiles);
        allFileRel.sort(Comparator.naturalOrder());
        String corpusAllFilesSha = sha256(String.join("\n", allFileRel));
        // erb+erh 路径集（任务书 4517 口径）
        List<String> srcRel = new ArrayList<>();
        srcRel.addAll(erbRel);
        srcRel.addAll(erhRel);
        srcRel.sort(Comparator.naturalOrder());
        String corpusErbErhSha = sha256(String.join("\n", srcRel));

        String jdkVersion = System.getProperty("java.version");
        String jdkRuntime = System.getProperty("java.runtime.version");
        String jdkVendor = System.getProperty("java.vendor");
        String collatorClass = COLLATOR.getClass().getName();

        // 输入指纹：比对键集合 + collator 配置 + JDK 版本 一起进哈希
        String inputFingerprint = sha256(String.join("\n",
                "nameSetSha256=" + nameSetSha,
                "collator.locale=ja_JP",
                "collator.strength=TERTIARY",
                "collator.class=" + collatorClass,
                "jdk.version=" + jdkVersion,
                "jdk.runtime=" + jdkRuntime,
                "jdk.vendor=" + jdkVendor));

        // # 目录（loadOrder 的 hashDirs 特判，本语料应为空；记录供复核）
        List<String> hashDirs = new ArrayList<>();
        for (Path d : allDirs) {
            if (!d.equals(root) && d.getFileName().toString().contains("#")) {
                hashDirs.add(root.relativize(d).toString().replace('\\', '/'));
            }
        }

        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"schema\": \"").append(SCHEMA).append("\",\n");
        json.append("  \"generatedAt\": \"").append(java.time.Instant.now()).append("\",\n");
        json.append("  \"corpusRoot\": ").append(j(root.toString())).append(",\n");
        json.append("  \"kotlinReference\": {\n");
        json.append("    \"class\": \"com.kotera.port.core.frontend.LabelTable$Companion\",\n");
        json.append("    \"methods\": [\"loadOrder(Path,SymbolConfig)\", \"erhOrder(Path,SymbolConfig)\"],\n");
        json.append("    \"symbolConfigDefaults\": {\"ignoreCase\": true, \"sortFilenames\": true, \"debugMode\": false, \"collator\": \"JA_JP\"},\n");
        json.append("    \"erbCount\": ").append(erbRel.size()).append(",\n");
        json.append("    \"erhCount\": ").append(erhRel.size()).append(",\n");
        json.append("    \"erbPlusErhTotal\": ").append(erbRel.size() + erhRel.size()).append(",\n");
        json.append("    \"hashDirsContainingHash\": ").append(hashDirs.size()).append(",\n");
        json.append("    \"erbOrderSha256\": \"").append(erbSha).append("\",\n");
        json.append("    \"erhOrderSha256\": \"").append(erhSha).append("\",\n");
        json.append("    \"erbFirst3\": ").append(jArr(erbRel.subList(0, Math.min(3, erbRel.size())))).append(",\n");
        json.append("    \"erbLast3\": ").append(jArr(erbRel.subList(Math.max(0, erbRel.size() - 3), erbRel.size()))).append(",\n");
        json.append("    \"erhFirst3\": ").append(jArr(erhRel.subList(0, Math.min(3, erhRel.size())))).append(",\n");
        json.append("    \"erhLast3\": ").append(jArr(erhRel.subList(Math.max(0, erhRel.size() - 3), erhRel.size()))).append("\n");
        json.append("  },\n");
        json.append("  \"collator\": {\n");
        json.append("    \"locale\": \"ja_JP\",\n");
        json.append("    \"strength\": \"TERTIARY\",\n");
        json.append("    \"collatorClass\": ").append(j(collatorClass)).append(",\n");
        json.append("    \"jdkVersion\": ").append(j(jdkVersion)).append(",\n");
        json.append("    \"jdkRuntimeVersion\": ").append(j(jdkRuntime)).append(",\n");
        json.append("    \"jdkVendor\": ").append(j(jdkVendor)).append(",\n");
        json.append("    \"keyEncoding\": \"Collator.getCollationKey(name).toByteArray() unsigned-byte lex order\",\n");
        json.append("    \"keyByteOrderEqualsCompare\": ").append(equiv && globalEquiv).append(",\n");
        json.append("    \"perDirCheckedNames\": ").append(checkedNames).append(",\n");
        json.append("    \"perDirCheckedDirs\": ").append(checkedDirs).append(",\n");
        json.append("    \"distinctNamesChecked\": ").append(distinctNames.size()).append(",\n");
        json.append("    \"globalDistinctEquiv\": ").append(globalEquiv).append("\n");
        json.append("  },\n");
        json.append("  \"inputHashes\": {\n");
        json.append("    \"comparedNameSetSha256\": \"").append(nameSetSha).append("\",\n");
        json.append("    \"corpusAllFilesPathSetSha256\": \"").append(corpusAllFilesSha).append("\",\n");
        json.append("    \"corpusErbErhPathSetSha256\": \"").append(corpusErbErhSha).append("\",\n");
        json.append("    \"inputFingerprintSha256\": \"").append(inputFingerprint).append("\"\n");
        json.append("  },\n");
        json.append("  \"artifactHashes\": {\n");
        json.append("    \"load-order-erb.txt\": \"").append(erbTxtSha).append("\",\n");
        json.append("    \"load-order-erh.txt\": \"").append(erhTxtSha).append("\",\n");
        json.append("    \"ja-jp-collation-keys.tsv\": \"").append(keyTxtSha).append("\"\n");
        json.append("  },\n");
        json.append("  \"generator\": {\n");
        json.append("    \"javaSource\": \"gen/LoadOrderDump.java\",\n");
        json.append("    \"runner\": \"gen/dump-load-order.ps1\",\n");
        json.append("    \"note\": \"runtime/build of erbcc-rs does NOT require JVM; data/ is frozen\"\n");
        json.append("  }\n");
        json.append("}\n");
        Files.write(outDir.resolve("load-order-manifest.json"), json.toString().getBytes(StandardCharsets.UTF_8));

        // ---- stdout 摘要（ASCII，避免控制台 cp936 乱码）----
        System.out.println("R9-A LoadOrderDump OK");
        System.out.println("corpusRoot=" + root);
        System.out.println("erbCount=" + erbRel.size() + " erhCount=" + erhRel.size() + " total=" + (erbRel.size() + erhRel.size()));
        System.out.println("hashDirsContainingHash=" + hashDirs.size());
        System.out.println("distinctNames=" + distinctNames.size() + " perDirCheckedNames=" + checkedNames + " perDirCheckedDirs=" + checkedDirs);
        System.out.println("keyByteOrderEqualsCompare=" + (equiv && globalEquiv) + " globalDistinctEquiv=" + globalEquiv);
        if (firstMismatch != null) System.out.println("firstMismatch=" + firstMismatch);
        System.out.println("erbOrderSha256=" + erbSha);
        System.out.println("erhOrderSha256=" + erhSha);
        System.out.println("comparedNameSetSha256=" + nameSetSha);
        System.out.println("inputFingerprintSha256=" + inputFingerprint);
        System.out.println("jdkVersion=" + jdkVersion + " collatorClass=" + collatorClass);
        System.out.println("erbFirst3=" + erbRel.subList(0, Math.min(3, erbRel.size())));
        System.out.println("erbLast3=" + erbRel.subList(Math.max(0, erbRel.size() - 3), erbRel.size()));
        System.out.println("erhFirst3=" + erhRel.subList(0, Math.min(3, erhRel.size())));
        System.out.println("erhLast3=" + erhRel.subList(Math.max(0, erhRel.size() - 3), erhRel.size()));

        if (!equiv || !globalEquiv) {
            System.err.println("FAIL-CLOSED: collation-key byte order != collator.compare; refusing to emit trusted data.");
            System.exit(1);
        }
    }

    /** 无符号字节字典序比较 CollationKey 字节（JDK CollationKey 自身排序即此语义）。 */
    static int compareKeyBytes(String a, String b) {
        byte[] xa = COLLATOR.getCollationKey(a).toByteArray();
        byte[] xb = COLLATOR.getCollationKey(b).toByteArray();
        int n = Math.min(xa.length, xb.length);
        for (int i = 0; i < n; i++) {
            int c = Integer.compare(xa[i] & 0xFF, xb[i] & 0xFF);
            if (c != 0) return c;
        }
        return Integer.compare(xa.length, xb.length);
    }

    static List<String> toRel(Path root, List<Path> paths) {
        List<String> out = new ArrayList<>();
        for (Path p : paths) {
            out.add(root.relativize(p).toString().replace('\\', '/'));
        }
        return out;
    }

    static String joinLf(List<String> lines) {
        return String.join("\n", lines) + (lines.isEmpty() ? "" : "\n");
    }

    static String sha256(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(d);
    }

    static String sha256File(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(p)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static String j(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static String jArr(List<String> xs) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) b.append(", ");
            b.append(j(xs.get(i)));
        }
        return b.append("]").toString();
    }
}

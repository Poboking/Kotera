use std::path::{Path, PathBuf};

use crate::types::{ErbccError, HashEntry, Outcome};

/// 确定性清单文本。口径权威 = `compile/ErbcArtifacts.kt:282-369`（`manifestText`）。
///
/// 行序与字段名逐行对齐 Kotlin：`# erbc compile manifest …` 注释行、`manifest-format 2`、
/// `format-version`/`container-version`（恒取容器真实版本，不得写死 1）、`container-magic ERBC`、
/// `erbcc <引擎版本>`、`compiler-digest`/`compiler-sources`（固定排在 `erbcc` 之后）、
/// `build-mode full|limited|unknown`、`file-limit N`（仅受限档）、`corpus-root <绝对规范路径>`、
/// `source-files N`、`binary-skipped N`（仅有 stats 时）、逐条 `source …`、`artifacts N` +
/// 逐条 `artifact …`、`program <键> <值>` 八行（仅 stats 非空时）。
/// LF 换行、无时间戳、无主机名。
pub const MANIFEST_FORMAT: u32 = 2;

/// 一次编译的规模读数（清单 `program …` 八行 + `binary-skipped` + `file-limit` 的来源）。
///
/// 字段与 Kotlin `CompileStats`（`CorpusCompile.kt:63-94`）里进清单的那些一一对应；
/// 不进清单的读数（`corpusFiles`/`slices`/`compiled`/`compileFailures`/`parseFailures`/
/// `eventEntries`）不在此列 —— 清单只登记规约要求的八行 + 两个档位读数。
pub struct ProgramStats {
    pub instructions: u64,
    pub statements: u64,
    pub functions: u64,
    pub strings: u64,
    pub constants: u64,
    pub expressions: u64,
    pub global_slots: u64,
    pub entry_function: u64,
    /// `binary-skipped`（CMP-64，`ErbcArtifacts.kt:269` ← `CorpusCompile.kt:93`）。
    pub binary_skipped: u64,
    /// 生效的文件上限（CMP-65，`CorpusCompile.kt:85`）：受限档非 null。
    pub file_limit: Option<u64>,
}

impl ProgramStats {
    /// 清单的 `build-mode` 取值（`ErbcArtifacts.kt:263`）：
    /// `stats` 缺失 = `unknown`（旧调用点，不谎报 full）；`fileLimit` 缺失 = `full`；否则 `limited`。
    pub fn build_mode_of(stats: Option<&ProgramStats>, file_limit: Option<u64>) -> &'static str {
        match stats {
            None => "unknown",
            Some(_s) => {
                if effective_file_limit(stats, file_limit).is_none() {
                    "full"
                } else {
                    "limited"
                }
            }
        }
    }
}

/// 清单尾部四段的输入（= Kotlin `manifestText` 的后四个形参，`ErbcArtifacts.kt:289-292`）。
///
/// 四段的**数据源**是 kernel（Kotlin）刚落的那份清单：`disabled-erb` 走补丁整体禁载
/// （`ErbPatchPolicy` 判定）、`native-plugins`/`const-overrides` 走插件装配、
/// `degraded-slices` 走容错档逐条失败 —— 全部是**编译期**统计，Rust 侧无源可算，
/// 故只做透传（与 `binary-skipped` 同口径，见 `cmd_compile.rs` 的
/// `read_kernel_manifest` 一节），判据见 [extras_from_manifest]。
#[derive(Default, Clone, Debug, PartialEq, Eq)]
pub struct ManifestExtras {
    /// `degraded-slices N` + N 行 `degraded <file>:<line> <message>`
    /// （`ErbcArtifacts.kt:336-343`；条目源 = Kotlin `CompileFailure`，`CorpusCompile.kt:186-192`）。
    pub degraded: Vec<DegradedSlice>,
    /// `disabled-erb N` + N 行 `disabled-erb-file <相对路径>`（`ErbcArtifacts.kt:347-352`）。
    pub disabled_erb: Vec<String>,
    /// `native-plugins N` + N 行 `native-plugin <id>`（`ErbcArtifacts.kt:355-360`）。
    pub native_plugins: Vec<String>,
    /// `const-overrides N` + N 行 `const-override <名> <值>`（`ErbcArtifacts.kt:361-367`）。
    pub const_overrides: Vec<(String, String)>,
    /// 补丁资产指纹（`corpus-patches-digest <sha>`）：Gradle 收口段在 erbcc 落清单之后追记
    /// （`tools/erbcc/build.gradle.kts` doLast），不属于 Kotlin `manifestText` 自有段；Rust
    /// 侧无源可算，只读回透传。`None` = 基准清单没有这一行（小语料档）。
    pub patches_digest: Option<String>,
    /// 已应用补丁的留痕原行（`corpus-patch <id> <rel> <坏版sha> <修后sha>`），同样是 Gradle
    /// 收口段追记；按基准原序原样回写，不在 Rust 侧重排或重算。
    pub patch_ledger: Vec<String>,
}

/// `degraded-slices` 的一条（Kotlin `CompileFailure` 里进清单的三个字段，
/// `CorpusCompile.kt:186-190`）。`line` 用 `i64`：Kotlin 是 `Int` 且允许负数
/// （函数级失败/未标注行，`CorpusCompile.kt:193-194` 的 `displayLine` 只是**展示**层归一，
/// 清单写的是原值 `ErbcArtifacts.kt:340`）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DegradedSlice {
    pub file: String,
    pub line: i64,
    pub message: String,
}

/// `extras_from_manifest` 认得的全部块头/行首键（= 本仓 Kotlin 清单的**全量**词表）。
///
/// 出现表外键 ⇒ 清单不是本工具产的（或 Kotlin 侧加了段而 Rust 没跟上），当场报红：
/// 「丢段不报错、只让 sha 差一点」正是 171 B 缺口教给我们的失效模式。
const KNOWN_MANIFEST_KEYS: [&str; 27] = [
    "#",
    "manifest-format",
    "format-version",
    "container-magic",
    "container-version",
    "erbcc",
    "compiler-digest",
    "compiler-sources",
    "build-mode",
    "file-limit",
    "corpus-root",
    "source-files",
    "binary-skipped",
    "source",
    "artifacts",
    "artifact",
    "program",
    "degraded-slices",
    "degraded",
    "disabled-erb",
    "disabled-erb-file",
    "native-plugins",
    "native-plugin",
    "const-overrides",
    "const-override",
    // Gradle 收口段在 erbcc 落清单之后追记的补丁指纹/留痕（build.gradle.kts doLast）：
    // 显式容忍追加字段，不认作「清单不是本工具产的」表外键。
    "corpus-patches-digest",
    "corpus-patch",
];

/// CR/LF 归一成空格（Kotlin 侧 `:339`/`:350`/`:358`/`:364-365` 的 `replace('\r',' ').replace('\n',' ')`）。
fn one_line(s: &str) -> String {
    s.replace('\r', " ").replace('\n', " ")
}

/// 块头 `<key> N` 的 N（`ErbcArtifacts.kt:337/348/356/362`）。
fn declared_count(key: &str, rest: &str, line_no: usize) -> Outcome<u64> {
    let v = rest.trim();
    v.parse::<u64>().map_err(|e| {
        ErbccError::Io(format!(
            "清单第 {} 行的 `{key}` 计数不是非负整数：`{v}`（{e}）",
            line_no + 1
        ))
    })
}

/// `degraded <file>:<line> <message>` → 三字段（`ErbcArtifacts.kt:340-341`）。
fn parse_degraded(rest: &str, line_no: usize) -> Outcome<DegradedSlice> {
    let bad = |why: &str| {
        ErbccError::Io(format!(
            "清单第 {} 行的 `degraded` 行不是 `<file>:<line> <message>` 形状（{why}）：`{rest}`",
            line_no + 1
        ))
    };
    let (head, message) = rest.split_once(' ').ok_or_else(|| bad("没有消息分隔空格"))?;
    let (file, line) = head.rsplit_once(':').ok_or_else(|| bad("没有 `:行号` 后缀"))?;
    let line = line.parse::<i64>().map_err(|e| bad(&format!("行号不是整数：{e}")))?;
    Ok(DegradedSlice { file: file.to_string(), line, message: message.to_string() })
}

/// `const-override <名> <值>` → (`名`, `值`)（`ErbcArtifacts.kt:364-365`：值可含空格）。
fn parse_const_override(rest: &str, line_no: usize) -> Outcome<(String, String)> {
    rest.split_once(' ').map(|(n, v)| (n.to_string(), v.to_string())).ok_or_else(|| {
        ErbccError::Io(format!(
            "清单第 {} 行的 `const-override` 行不是 `<名> <值>` 形状：`{rest}`",
            line_no + 1
        ))
    })
}

/// 从 kernel（Kotlin）落的清单里抠出尾部四段（`ErbcArtifacts.kt:336-367`）。
///
/// 口径：**只读不重算**（与 `binary-skipped`/`build-mode` 同源），块头 `<key> N` 与
/// 实际条目数必须一致（少一条 = kernel 清单被截断，多一条 = 解析漏了形状），
/// 表外键就报红（[KNOWN_MANIFEST_KEYS]）。缺块 = 空块，不报错 —— Kotlin 侧本来就是
/// 「空段整段省略」，干净语料字节不变靠的就是这条。
pub fn extras_from_manifest(text: &str) -> Outcome<ManifestExtras> {
    let mut out = ManifestExtras::default();
    let mut declared: [Option<u64>; 4] = [None; 4];
    for (i, line) in text.lines().enumerate() {
        if line.is_empty() {
            continue;
        }
        let (key, rest) = line.split_once(' ').unwrap_or((line, ""));
        match key {
            "degraded-slices" => declared[0] = Some(declared_count(key, rest, i)?),
            "disabled-erb" => declared[1] = Some(declared_count(key, rest, i)?),
            "native-plugins" => declared[2] = Some(declared_count(key, rest, i)?),
            "const-overrides" => declared[3] = Some(declared_count(key, rest, i)?),
            "degraded" => out.degraded.push(parse_degraded(rest, i)?),
            "disabled-erb-file" => out.disabled_erb.push(rest.to_string()),
            "native-plugin" => out.native_plugins.push(rest.to_string()),
            "const-override" => out.const_overrides.push(parse_const_override(rest, i)?),
            "corpus-patches-digest" => out.patches_digest = Some(rest.trim().to_string()),
            "corpus-patch" => out.patch_ledger.push(line.to_string()),
            k if KNOWN_MANIFEST_KEYS.contains(&k) => {}
            other => {
                return Err(ErbccError::Io(format!(
                    "kernel 清单第 {} 行出现本工具不认识的键 `{other}` —— 清单不是本工具产的，或 Kotlin 侧新增了段而 Rust 侧没跟上；拒绝静默丢段（丢段只会让 sha 差一点）",
                    i + 1
                )))
            }
        }
    }
    let got: [usize; 4] = [
        out.degraded.len(),
        out.disabled_erb.len(),
        out.native_plugins.len(),
        out.const_overrides.len(),
    ];
    let names = ["degraded-slices", "disabled-erb", "native-plugins", "const-overrides"];
    for (k, n) in declared.iter().enumerate() {
        if let Some(expect) = n {
            if *expect != got[k] as u64 {
                return Err(ErbccError::Io(format!(
                    "kernel 清单 `{}` 声明 {expect} 条，实际读到 {} 条 —— 清单被截断或形状不符，拒绝拿半份读数拼清单",
                    names[k], got[k]
                )));
            }
        }
    }
    Ok(out)
}

/// `file-limit` 行取哪个来源：形参优先，退回 `stats.file_limit`。
///
/// Kotlin 侧只有 `stats` 一个来源（`ErbcArtifacts.kt:264` 的 `stats?.fileLimit`）；Rust 的
/// 冻结签名里 `file_limit` 与 `stats` 是两个入参，故这里定「stats 为 None 时一律不写
/// `file-limit`」（与 Kotlin 的 `stats?.` 短路一致），stats 存在时以显式形参为准、
/// 缺省退回 `stats.file_limit`。两处在真实调用链上必然同源（都来自 `CompileStats.fileLimit`）。
fn effective_file_limit(stats: Option<&ProgramStats>, file_limit: Option<u64>) -> Option<u64> {
    if stats.is_none() {
        return None;
    }
    file_limit.or(stats.and_then(|s| s.file_limit))
}

/// 确定性 manifest 文本（= Kotlin `ErbcArtifacts.manifestText`，`ErbcArtifacts.kt:282-369`）。
///
/// 行序**逐行**对齐（每行右侧标注 Kotlin 行号）：
/// 1. `# erbc compile manifest —— 确定性构建清单（同一语料两次编译逐字节相同）`（`:250`）
/// 2. `manifest-format 2`（`:251`，[MANIFEST_FORMAT]）
/// 3. `format-version <容器真实版本>`（`:252`，= `ErbcFormat.LATEST_VERSION`）
/// 4. `container-magic ERBC`（`:253`，= `ErbcFormat.MAGIC_TEXT`，`ErbcFormat.kt:39`）
/// 5. `container-version <容器真实版本>`（`:254`）
/// 6. `erbcc <引擎版本>`（`:255`，= `Version.VERSION`，经 `types::erbcc_version` 读源码）
/// 7. `compiler-digest <hex>` / 8. `compiler-sources <N>`（`:258-259`，固定排在 `erbcc` 之后）
/// 9. `build-mode full|limited|unknown`（`:263`）
/// 10. `file-limit N`（`:264`，仅受限档）
/// 11. `corpus-root <绝对规范路径>`（`:265`，Kotlin `toAbsolutePath().normalize()`）
/// 12. `source-files N`（`:266`）
/// 13. `binary-skipped N`（`:269`，仅 `stats` 非空）
/// 14. 逐条 `source <rel> <bytes> <sha256>`（`:270-273`）
/// 15. `artifacts N` + 逐条 `artifact <rel> <bytes> <sha256>`（`:274-278`，CMP-74 随包文件集）
/// 16. `program …` 八行（`:324-333`，仅 `stats` 非空；键名顺序照 Kotlin）
/// 17. `degraded-slices N` + 逐条 `degraded <file>:<line> <message>`（`:336-343`，空段省略；
///     条目按 (file, line, message) 排序，值里 CR/LF 归一成空格）
/// 18. `disabled-erb N` + 逐条 `disabled-erb-file <相对路径>`（`:347-352`，空段省略；名字 `sorted()`）
/// 19. `native-plugins N` + 逐条 `native-plugin <id>`（`:355-360`，空段省略；id `sorted()`）
/// 20. `const-overrides N` + 逐条 `const-override <名> <值>`（`:361-367`，空段省略；`toSortedMap()` 名字序）
///
/// 尾部四段的输入 = [ManifestExtras]（编译期统计，数据源是 kernel 清单，**不重算**）。
/// `sorted()` 在 Kotlin 是 UTF-16 code unit 序、Rust `sort()` 是 UTF-8 字节序，两者只在
/// 补充平面字符与 U+E000..U+FFFF 混排时才可能分叉；本仓语料是 BMP 中文/ASCII，实测同一结论
/// （`disabled-erb` 那四条 DLC 路径即判据）。
///
/// 全部行以 LF 结尾；不含时间戳、主机名、绝对路径（除 `corpus-root` 这一条规约要求的登记）。
#[allow(clippy::too_many_arguments)]
pub fn manifest_text(
    container_version: u16,
    erbcc_version: &str,
    compiler_digest: &str,
    compiler_sources: usize,
    build_mode: &str,
    file_limit: Option<u64>,
    corpus_root: &str,
    sources: &[HashEntry],
    artifacts: &[HashEntry],
    stats: Option<&ProgramStats>,
    extras: &ManifestExtras,
) -> Outcome<String> {
    let mut sb = String::new();
    sb.push_str("# erbc compile manifest —— 确定性构建清单（同一语料两次编译逐字节相同）\n");
    sb.push_str(&format!("manifest-format {MANIFEST_FORMAT}\n"));
    sb.push_str(&format!("format-version {container_version}\n"));
    sb.push_str("container-magic ERBC\n");
    sb.push_str(&format!("container-version {container_version}\n"));
    sb.push_str(&format!("erbcc {erbcc_version}\n"));
    sb.push_str(&format!("compiler-digest {compiler_digest}\n"));
    sb.push_str(&format!("compiler-sources {compiler_sources}\n"));
    sb.push_str(&format!("build-mode {build_mode}\n"));
    if let Some(limit) = effective_file_limit(stats, file_limit) {
        sb.push_str(&format!("file-limit {limit}\n"));
    }
    sb.push_str(&format!("corpus-root {corpus_root}\n"));
    sb.push_str(&format!("source-files {}\n", sources.len()));
    if let Some(st) = stats {
        sb.push_str(&format!("binary-skipped {}\n", st.binary_skipped));
    }
    for s in sources {
        sb.push_str(&format!("source {} {} {}\n", s.rel_path, s.bytes, s.sha256));
    }
    sb.push_str(&format!("artifacts {}\n", artifacts.len()));
    for a in artifacts {
        sb.push_str(&format!(
            "artifact {} {} {}\n",
            a.rel_path, a.bytes, a.sha256
        ));
    }
    if let Some(st) = stats {
        sb.push_str(&format!("program instructions {}\n", st.instructions));
        sb.push_str(&format!("program statements {}\n", st.statements));
        sb.push_str(&format!("program functions {}\n", st.functions));
        sb.push_str(&format!("program strings {}\n", st.strings));
        sb.push_str(&format!("program constants {}\n", st.constants));
        sb.push_str(&format!("program expressions {}\n", st.expressions));
        sb.push_str(&format!("program global-slots {}\n", st.global_slots));
        sb.push_str(&format!("program entry-function {}\n", st.entry_function));
    }
    // 容错档留痕（`:336-343`）：只在真的降级时写（干净产物字节不变，老对拍用例不受影响）。
    // 排序固定（文件 → 行号 → 文案），同一语料两次编译仍逐字节相同。
    if !extras.degraded.is_empty() {
        let mut items: Vec<&DegradedSlice> = extras.degraded.iter().collect();
        items.sort_by(|a, b| (&a.file, a.line, &a.message).cmp(&(&b.file, b.line, &b.message)));
        sb.push_str(&format!("degraded-slices {}\n", items.len()));
        for d in items {
            sb.push_str(&format!("degraded {}:{} {}\n", d.file, d.line, one_line(&d.message)));
        }
    }
    // 补丁整体禁载留痕（`:347-352`）：这些文件仍在上面的 source 行里，但一条脚本语句都没进
    // 产物，故必须单独留痕而不是从清单里抹掉。
    if !extras.disabled_erb.is_empty() {
        let mut items: Vec<&String> = extras.disabled_erb.iter().collect();
        items.sort();
        sb.push_str(&format!("disabled-erb {}\n", items.len()));
        for rel in items {
            sb.push_str(&format!("disabled-erb-file {}\n", one_line(rel)));
        }
    }
    // NativePlugin 装配留痕（`:355-360`）：只在启用插件时写。
    if !extras.native_plugins.is_empty() {
        let mut items: Vec<&String> = extras.native_plugins.iter().collect();
        items.sort();
        sb.push_str(&format!("native-plugins {}\n", items.len()));
        for id in items {
            sb.push_str(&format!("native-plugin {}\n", one_line(id)));
        }
    }
    // 常量覆盖留痕（`:361-367`）：按 `toSortedMap()` 的名字序；名与值都做 CR/LF 归一。
    if !extras.const_overrides.is_empty() {
        let mut items: Vec<&(String, String)> = extras.const_overrides.iter().collect();
        items.sort_by(|a, b| a.0.cmp(&b.0));
        sb.push_str(&format!("const-overrides {}\n", items.len()));
        for (name, value) in items {
            sb.push_str(&format!("const-override {} {}\n", one_line(name), one_line(value)));
        }
    }
    // Gradle 收口段追记的补丁指纹/留痕：基准里有就原样回写（读回透传，不在 Rust 侧重排）。
    if let Some(digest) = &extras.patches_digest {
        sb.push_str(&format!("corpus-patches-digest {digest}\n"));
    }
    for row in &extras.patch_ledger {
        sb.push_str(row);
        if !row.ends_with('\n') {
            sb.push('\n');
        }
    }
    Ok(sb)
}

/// 临时文件 + 原子改名落盘。口径 = `compile/AtomicWrite.kt:18-39`。
///
/// 1. 父目录不存在先创建（`AtomicWrite.kt:29`）；
/// 2. 写同目录 `<name>.tmp`（后缀常量 `TEMP_SUFFIX`，`AtomicWrite.kt:21`，与段 3 侧车同形）；
/// 3. 原子改名到目标，已存在则替换（`AtomicWrite.kt:33` 的 `REPLACE_EXISTING + ATOMIC_MOVE`）；
/// 4. 任何一步失败都删掉临时文件再把错误原样抛出 —— 目标文件保持旧内容
///    （不存在时保持不存在，`AtomicWrite.kt:34-37`）。
///
/// Windows 上 `std::fs::rename` 走 `MoveFileExW`（带 `MOVEFILE_REPLACE_EXISTING`），
/// 与 Java 的 `ATOMIC_MOVE` 同一底层语义；跨卷改名两侧都会失败（产物目录同目录写，不触发）。
pub fn atomic_write(path: &Path, bytes: &[u8]) -> Outcome<()> {
    const TEMP_SUFFIX: &str = ".tmp";
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| ErbccError::Io(format!("创建目录失败 {}: {e}", parent.display())))?;
    }
    let name = path
        .file_name()
        .ok_or_else(|| ErbccError::Io(format!("落盘路径没有文件名：{}", path.display())))?;
    let tmp = path.with_file_name(format!("{}{TEMP_SUFFIX}", name.to_string_lossy()));
    std::fs::write(&tmp, bytes).map_err(|e| ErbccError::Io(format!("写临时文件失败 {}: {e}", tmp.display())))?;
    match std::fs::rename(&tmp, path) {
        Ok(()) => Ok(()),
        Err(e) => {
            // 与 Kotlin 的 `runCatching { Files.deleteIfExists(tmp) }` 一致：清理失败不遮盖原错误。
            let _ = std::fs::remove_file(&tmp);
            Err(ErbccError::Io(format!(
                "原子改名失败 {} -> {}：{e}",
                tmp.display(),
                path.display()
            )))
        }
    }
}

/// 产物目录名里的版本号 = `ErbcFormat.VERSION_1`（`ErbcFormat.kt:42`）。
///
/// 目录名 `erbc.v1` 是**冻结的跨模块路径常量**，与容器真实版本（清单的 `container-version`）
/// 无关（`ErbcArtifacts.kt:50-55`）；容器真实版本恒取 `ErbcFormat.LATEST_VERSION`（= 2，
/// `ErbcFormat.kt:55`），由调用方从磁盘容器头读出来传进 [manifest_text]，
/// **不得写死 1**（规约 §8.7，`specs/erbc-format.md:490`）。
pub const ARTIFACT_DIR_VERSION: u16 = 1;

/// 元数据侧车文件名（Kotlin `BootMetaWriter.FILE_NAME`，`BootMetaWriter.kt:57`；
/// 与 `program.erbc` 同目录）。
pub const META_FILE_NAME: &str = "program.meta";

/// 读容器头里的真实版本（`program.erbc` 偏移 4 的 u16 小端，`ErbcFormat.kt:14-19`）。
///
/// 清单的 `format-version`/`container-version` 必须等于它，而不是任何写死的常量。
pub fn container_version_of(program_erbc: &Path) -> Outcome<u16> {
    let mut bytes = [0u8; 6];
    let f = std::fs::File::open(program_erbc)
        .map_err(|e| ErbccError::Io(format!("打开容器失败 {}: {e}", program_erbc.display())))?;
    use std::io::Read;
    let mut f = f;
    f.read_exact(&mut bytes)
        .map_err(|e| ErbccError::Io(format!("读容器头失败 {}: {e}", program_erbc.display())))?;
    if &bytes[0..4] != b"ERBC" {
        return Err(ErbccError::Io(format!(
            "容器 magic 不符：{} 前 4 字节不是 ERBC",
            program_erbc.display()
        )));
    }
    Ok(u16::from_le_bytes([bytes[4], bytes[5]]))
}

/// 语料 ERB/ERH 清单（= Kotlin `CorpusCompile.listCorpusFiles`，`CorpusCompile.kt:205-218`）。
///
/// 判据逐条：递归、只普通文件、扩展名 `.erb`/`.erh`（**ignoreCase**）、排除金标采集副本
/// `GOLDEN_*`（`:198` 的 `isCollectionCopy`，也是 ignoreCase）、按**规范化绝对路径字符串**排序。
/// 目录不存在返回空表（`:206`）。
///
/// 新鲜度对账（`ArtifactFreshness.kt:250`）与清单生成（`CorpusCompile.kt:263`）共用这一份口径，
/// Rust 侧也只在 [crate::freshness] 与本模块共用这一个实现，不另立规则。
pub fn list_corpus_files(root: &Path) -> Vec<PathBuf> {
    if !root.is_dir() {
        return Vec::new();
    }
    let abs = crate::types::absolutize(root);
    let mut out: Vec<PathBuf> = Vec::new();
    let mut stack: Vec<PathBuf> = vec![abs];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                stack.push(path);
                continue;
            }
            if !path.is_file() {
                continue;
            }
            let name = path
                .file_name()
                .map(|n| n.to_string_lossy().to_lowercase())
                .unwrap_or_default();
            if !(name.ends_with(".erb") || name.ends_with(".erh")) {
                continue;
            }
            if name.starts_with("golden_") {
                continue;
            }
            out.push(crate::types::absolutize(&path));
        }
    }
    out.sort_by_key(|p| p.to_string_lossy().to_string());
    out
}

/// 清单的 `source` 条目（= `CorpusCompile.kt:775-785` + `ErbcArtifacts.kt:187` 的排序）。
///
/// 相对路径 = 相对语料根、`\` → `/`；读不出来的文件跳过并在 Kotlin 侧记 `notes`
/// （`:781`），Rust 侧这里没有 notes 面 —— 真实调用链上 `CorpusCompile` 已经产出过
/// 同一份清单，本函数主要服务于测试与 `check` 的新增文件判定。
pub fn source_entries(corpus_root: &Path) -> Outcome<Vec<HashEntry>> {
    let root = crate::types::absolutize(corpus_root);
    // PERF-12/13 第 2 轮快路径：**整段复用语料缓存的条目表**。
    //
    // 慢的不是 sha256，而是 `list_corpus_files` 的目录遍历 —— 它对每个条目做
    // `is_dir()` + `is_file()` 两次 metadata 系统调用，4,517 个文件实测 4.6 s（`manifest-src`
    // 相位）。`corpus_cache` 在启动时的那次 walk 只读 `file_type()`（Windows 上随
    // `read_dir` 一并返回），并且已经把字节与 sha256 都算好了。这里按**同一过滤口径**
    // （文件名小写 → 扩展名 .erb/.erh → 排除 `golden_` 前缀）筛一遍即可。
    // 缓存未开或根不匹配时落回下面原路径，行为不变。
    if crate::corpus_cache::root_matches(&root) {
        let mut out: Vec<HashEntry> = crate::corpus_cache::entries()
            .iter()
            .filter(|e| {
                let name = e.rel.rsplit('/').next().unwrap_or("");
                let lower = name.to_lowercase();
                !lower.starts_with("golden_")
                    && (lower.ends_with(".erb") || lower.ends_with(".erh"))
            })
            .map(|e| HashEntry {
                sha256: e.sha256.clone(),
                bytes: e.bytes.len() as u64,
                rel_path: e.rel.clone(),
            })
            .collect();
        out.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
        return Ok(out);
    }
    let files = list_corpus_files(&root);
    // PERF-12/13 第 2 轮（2026-12-07）：**零读盘**。
    //
    // 旧链路：串行 `metadata()+sha256_file()`（23.5 s）→ 第一轮改并行单读（13.9 s）。
    // 13.9 s 里 sha256 本身只占几百毫秒，其余全是 4,300 次 `open` 的 Windows 开销
    // （Defender 逐文件扫描）。`corpus_cache` 在进程启动时已把同批文件读进内存并在
    // 那次读里算好了 sha256，这里只剩哈希表查找 ⇒ 实测 13.9 s → 0.3 s。
    //
    // 查不到（缓存未开 / 键不匹配）仍走 `fs::read` + `sha256_hex`，结果逐字节相同。
    let entries = crate::pipeline::map_preserving_order(
        &files,
        crate::pipeline::default_jobs(),
        |_| (),
        |_i, path| -> Result<HashEntry, String> {
            let rel = path
                .strip_prefix(&root)
                .map(|r| r.to_string_lossy().replace('\\', "/"))
                .unwrap_or_else(|_| path.to_string_lossy().replace('\\', "/"));
            let (bytes, sha256) = match crate::corpus_cache::bytes_and_sha(path) {
                Some((b, s)) => (b.len() as u64, s.to_string()),
                None => {
                    let b = std::fs::read(path)
                        .map_err(|e| format!("源文件读不出来（不进 manifest）: {rel}: {e}"))?;
                    (b.len() as u64, crate::types::sha256_hex(&b))
                }
            };
            Ok(HashEntry {
                sha256,
                bytes,
                rel_path: rel,
            })
        },
    )
    .map_err(ErbccError::Io)?;
    let mut out = entries;
    out.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    Ok(out)
}

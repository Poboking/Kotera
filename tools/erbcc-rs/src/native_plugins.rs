//! NativePlugin 账本读取端：`specs/native-plugins.input.yaml` 的**唯一手写权威** → Rust 判定。
//!
//! 解析 R9 无 java 编译链需要的面：
//! - `enabled: true` 的插件 id（= Kotlin `NativePluginData.ENABLED_IDS`，manifest `native-plugin` 行）；
//! - 启用插件的 `constOverrides`（= Kotlin `NativePluginAssembly.resolve(...).constOverrides`，
//!   manifest `const-override` 行 + meta `str-constants` 的哨兵底色）。
//! - 各插件的 `enabled` / `erbPathPrefixes`（= `NativePluginData.PLUGINS` 描述符投影）：
//!   `--native-plugins <id[,id...]>` 的选择集（`NativePluginAssembly.resolve`）、已启用插件路径的
//!   互斥闸（`Main.kt:310-340`）、未启用插件前缀派生的禁载规则（`ErbDisablePlan.ledgerDerived`）。
//!
//! 口径对齐（只读核对，不得自创）：
//! - 生成器 `devtools/gen_native_plugins.py` 把同一份 YAML 投影成 `NativePluginData.kt`；
//!   本模块是**第二个读者**，不做第二份手写表（D2 的「冻结表必须带生成脚本/输入哈希」
//!   精神：真源仍是 YAML，读不到/格式不合就报错，不静默退化成空表）。
//! - 启用集合缺省 = `ENABLED_IDS`（`Main.kt:533`）；`--native-plugins <id[,id...]>`
//!   显式覆盖（`none/off/0/false` 或空白 = 全关）。
//! - 常量名/值都保留 YAML 原样大小写：manifest 的 `const-override` 行写原样
//!   （`ErbcArtifacts.kt:361-367`），meta 的 `str-constants` 由消费方自行大写归一
//!   （`CorpusCompile.kt:1558`）。
//!
//! 解析器只支持本仓 schema 用到的 YAML 子集（块式 map/list + 标量），遇到表外顶层键、
//! 缺 `schema`/`plugins`、缺 `id`/`enabled`、启用插件间同名覆盖，一律报错——这些错都
//! 意味着账本形状已变而本读者没跟上，静默半解析会产出「插件没生效」的假绿。

use std::path::Path;

use crate::types::{ErbccError, Outcome};

/// 账本相对仓库根的路径（`find_repo_root` 的根 = 含 `core-vm/` 的 `kotera-android`）。
pub const LEDGER_REL: &str = "specs/native-plugins.input.yaml";

/// 认可的 schema 版本（`specs/native-plugins.input.yaml:31`）。
pub const SCHEMA: &str = "kotera.native-plugins-input/v2";

/// 账本投影：启用顺序 = YAML 记录序；覆盖表 = 启用插件按记录序拼接。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PluginLedger {
    /// `enabled: true` 的插件 id（原样大小写，保持 YAML 序）。
    pub enabled_ids: Vec<String>,
    /// `constOverrides` 并集（原名 → 原值，YAML 序）。
    pub const_overrides: Vec<(String, String)>,
    /// 账本里每个插件的描述符投影（YAML 记录序）。
    pub plugins: Vec<PluginDesc>,
}

/// 单个插件的账本描述符（只保留编译期需要的三个字段）。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PluginDesc {
    pub id: String,
    pub enabled: bool,
    /// `erbPathPrefixes`（原名，YAML 序；`/` 结尾 = 目录前缀）。
    pub erb_path_prefixes: Vec<String>,
    pub const_overrides: Vec<(String, String)>,
}

/// `NativePluginAssembly.resolve` 的结果投影（+ 三处来源的路径规则）。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SelectedPlugins {
    /// 本次启用的插件 id（描述符序）。
    pub active_ids: Vec<String>,
    /// 启用插件的常量覆盖（描述符序拼接；同名冲突已报错）。
    pub const_overrides: Vec<(String, String)>,
    /// 账本 `enabled: true` 插件拥有的路径前缀（互斥闸判据）。
    pub enabled_prefixes: Vec<String>,
    /// 账本 `enabled: false` 插件的前缀，投影成禁载规则（恒生效）。
    pub derived_disable_rules: Vec<String>,
}

/// `NativePluginAssembly.parseEnabledIds`（`NativePluginAssembly.kt:37-45`）：
/// 空白 / `none/off/0/false`（大小写不敏感）→ 空表；否则按逗号分隔、去空白、小写归一（保序去重）。
pub fn parse_enabled_ids(raw: &str) -> Vec<String> {
    let trimmed = raw.trim();
    let lc = trimmed.to_lowercase();
    if trimmed.is_empty() || matches!(lc.as_str(), "none" | "off" | "0" | "false") {
        return Vec::new();
    }
    let mut out: Vec<String> = Vec::new();
    for tok in trimmed.split(',') {
        let t = tok.trim().to_lowercase();
        if !t.is_empty() && !out.contains(&t) {
            out.push(t);
        }
    }
    out
}

/// `NativePluginAssembly.resolve` + 账本派生禁载表（`Main.kt:579-610`）。
/// `raw == None` 等价 Kotlin 缺省（启用账本 `enabled: true` 集合）。
pub fn select(ledger: &PluginLedger, raw: Option<&str>) -> Result<SelectedPlugins, String> {
    let requested: Vec<String> = match raw {
        None => {
            let mut v: Vec<String> = Vec::new();
            for id in &ledger.enabled_ids {
                let t = id.trim().to_lowercase();
                if !t.is_empty() && !v.contains(&t) {
                    v.push(t);
                }
            }
            v
        }
        Some(r) => parse_enabled_ids(r),
    };
    let known: Vec<String> = ledger.plugins.iter().map(|p| p.id.to_lowercase()).collect();
    let mut unknown: Vec<String> = requested
        .iter()
        .filter(|r| !known.contains(r))
        .cloned()
        .collect();
    unknown.sort();
    unknown.dedup();
    if !unknown.is_empty() {
        return Err(format!(
            "--native-plugins 含未知 id: {}（清单在 specs/native-plugins.input.yaml）",
            unknown.join("、")
        ));
    }
    let active: Vec<&PluginDesc> = ledger
        .plugins
        .iter()
        .filter(|p| requested.contains(&p.id.to_lowercase()))
        .collect();
    let mut overrides: Vec<(String, String)> = Vec::new();
    let mut owners: Vec<(String, String)> = Vec::new();
    for p in &active {
        for (name, value) in &p.const_overrides {
            if let Some((_, prev)) = owners.iter().find(|(n, _)| n == name) {
                return Err(format!(
                    "NativePlugin 清单冲突：常量 {name} 同时被 {prev} 与 {} 覆盖",
                    p.id
                ));
            }
            owners.push((name.clone(), p.id.clone()));
            overrides.push((name.clone(), value.clone()));
        }
    }
    Ok(SelectedPlugins {
        active_ids: active.iter().map(|p| p.id.clone()).collect(),
        const_overrides: overrides,
        enabled_prefixes: ledger
            .plugins
            .iter()
            .filter(|p| p.enabled)
            .flat_map(|p| p.erb_path_prefixes.iter().cloned())
            .collect(),
        derived_disable_rules: ledger
            .plugins
            .iter()
            .filter(|p| !p.enabled)
            .flat_map(|p| p.erb_path_prefixes.iter().cloned())
            .collect(),
    })
}

/// 读 `<repo_root>/specs/native-plugins.input.yaml` 并投影（失败一律 `Err`）。
pub fn load(repo_root: &Path) -> Outcome<PluginLedger> {
    let path = repo_root.join(LEDGER_REL);
    let text = std::fs::read_to_string(&path)
        .map_err(|e| ErbccError::Io(format!("读不到 NativePlugin 账本 {}: {e}", path.display())))?;
    parse(&text).map_err(|e| ErbccError::Io(format!("NativePlugin 账本 {} 解析失败: {e}", path.display())))
}

struct PluginRec {
    id: String,
    enabled: Option<bool>,
    overrides: Vec<(String, String)>,
    prefixes: Vec<String>,
}

/// 解析 YAML 子集（见模块 KDoc 的失败面）。缩进按**空格数**判定，制表符报错。
pub fn parse(text: &str) -> Result<PluginLedger, String> {
    let mut schema_ok = false;
    let mut plugins_seen = false;
    let mut recs: Vec<PluginRec> = Vec::new();
    let mut cur: Option<PluginRec> = None;
    let mut in_const = false;
    let mut in_prefixes = false;

    for (lineno, raw) in text.lines().enumerate() {
        let lineno = lineno + 1;
        let line = raw.trim_end_matches('\r');
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if line.contains('\t') {
            return Err(format!("第 {lineno} 行含制表符（本 schema 只用空格缩进）"));
        }
        let indent = line.len() - line.trim_start_matches(' ').len();
        match indent {
            0 => {
                if let Some(v) = trimmed.strip_prefix("schema:") {
                    let v = v.trim();
                    if v != SCHEMA {
                        return Err(format!("第 {lineno} 行 schema = {v}，本读者只认 {SCHEMA}"));
                    }
                    schema_ok = true;
                } else if trimmed == "plugins:" {
                    plugins_seen = true;
                } else {
                    return Err(format!("第 {lineno} 行是表外顶层键：{trimmed}"));
                }
            }
            2 => {
                if !plugins_seen {
                    return Err(format!("第 {lineno} 行出现在 plugins: 之前"));
                }
                let Some(item) = trimmed.strip_prefix("- ") else {
                    return Err(format!("第 {lineno} 行缩进 2 却不是列表项：{trimmed}"));
                };
                let (key, value) = split_kv(item, lineno)?;
                if key != "id" {
                    return Err(format!("第 {lineno} 行插件首键不是 id：{key}"));
                }
                if let Some(prev) = cur.take() {
                    recs.push(prev);
                }
                cur = Some(PluginRec {
                    id: value.to_string(),
                    enabled: None,
                    overrides: Vec::new(),
                    prefixes: Vec::new(),
                });
                in_const = false;
                in_prefixes = false;
            }
            4 => {
                let rec = cur
                    .as_mut()
                    .ok_or_else(|| format!("第 {lineno} 行出现在任何插件记录之前"))?;
                let (key, value) = split_kv(trimmed, lineno)?;
                in_const = false;
                in_prefixes = false;
                match key {
                    "enabled" => {
                        rec.enabled = Some(match value {
                            "true" => true,
                            "false" => false,
                            other => {
                                return Err(format!("第 {lineno} 行 enabled = {other}（只认 true/false）"))
                            }
                        })
                    }
                    "constOverrides" => {
                        if !value.is_empty() {
                            return Err(format!("第 {lineno} 行 constOverrides 必须是块式映射"));
                        }
                        in_const = true;
                    }
                    "erbPathPrefixes" => {
                        if !value.is_empty() {
                            return Err(format!(
                                "第 {lineno} 行 erbPathPrefixes 必须是块式列表"
                            ));
                        }
                        in_prefixes = true;
                    }
                    // 其余插件级键（displayNameKey / nativeMethods / transportId /
                    // configFields）与编译判定无关，按 schema 忽略。
                    _ => {}
                }
            }
            n if n >= 6 => {
                if in_const {
                    let rec = cur
                        .as_mut()
                        .ok_or_else(|| format!("第 {lineno} 行出现在任何插件记录之前"))?;
                    let (name, value) = split_kv(trimmed, lineno)?;
                    rec.overrides.push((name.to_string(), unquote(value).to_string()));
                } else if in_prefixes {
                    let rec = cur
                        .as_mut()
                        .ok_or_else(|| format!("第 {lineno} 行出现在任何插件记录之前"))?;
                    let Some(item) = trimmed.strip_prefix("- ") else {
                        return Err(format!(
                            "第 {lineno} 行在 erbPathPrefixes 下不是列表项：{trimmed}"
                        ));
                    };
                    rec.prefixes.push(unquote(item.trim()).to_string());
                }
            }
            n => {
                return Err(format!("第 {lineno} 行缩进 {n} 不在本 schema 的 0/2/4/≥6 档内"));
            }
        }
    }
    if let Some(rec) = cur.take() {
        recs.push(rec);
    }
    if !schema_ok {
        return Err("缺少 schema 行（或不在首部）".to_string());
    }
    if !plugins_seen {
        return Err("缺少 plugins: 段".to_string());
    }
    if recs.is_empty() {
        return Err("plugins: 下没有任何条目（空账本不允许冒充「全部禁载」）".to_string());
    }

    let mut ledger = PluginLedger::default();
    let mut owner: std::collections::HashMap<&str, &str> = std::collections::HashMap::new();
    for rec in &recs {
        let enabled = rec
            .enabled
            .ok_or_else(|| format!("插件 {} 缺 enabled 布尔", rec.id))?;
        ledger.plugins.push(PluginDesc {
            id: rec.id.clone(),
            enabled,
            erb_path_prefixes: rec.prefixes.clone(),
            const_overrides: rec.overrides.clone(),
        });
        if !enabled {
            continue;
        }
        ledger.enabled_ids.push(rec.id.clone());
        for (name, value) in &rec.overrides {
            if let Some(prev) = owner.insert(name.as_str(), rec.id.as_str()) {
                return Err(format!(
                    "NativePlugin 清单冲突：常量 {name} 同时被 {prev} 与 {} 覆盖",
                    rec.id
                ));
            }
            ledger
                .const_overrides
                .push((name.clone(), value.clone()));
        }
    }
    Ok(ledger)
}

/// `key: value` 切分（键去空白；值可空串）。
fn split_kv(line: &str, lineno: usize) -> Result<(&str, &str), String> {
    let Some((k, v)) = line.split_once(':') else {
        return Err(format!("第 {lineno} 行不是 key: value 形态：{line}"));
    };
    let k = k.trim();
    if k.is_empty() {
        return Err(format!("第 {lineno} 行键为空"));
    }
    Ok((k, v.trim()))
}

/// 去掉一层配对的单/双引号（本 schema 的标量不含转义）。
fn unquote(v: &str) -> &str {
    let b = v.as_bytes();
    if b.len() >= 2 && (b[0] == b'\'' || b[0] == b'"') && b[b.len() - 1] == b[0] {
        &v[1..v.len() - 1]
    } else {
        v
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = r#"# 注释
schema: kotera.native-plugins-input/v2

plugins:
  - id: ai-chat
    enabled: true
    displayNameKey: aiChatName
    nativeMethods:
      - ModelSet
    constOverrides:
      模型API: 'native:ai-chat'
      模型Key: 'native:settings'
      模型名称: 'native:settings'
    configFields:
      - id: endpoint
        secret: false
  - id: dormant
    enabled: false
    constOverrides:
      X: 'y'
"#;

    #[test]
    fn parses_enabled_and_overrides() {
        let l = parse(SAMPLE).expect("应解析成功");
        assert_eq!(l.enabled_ids, vec!["ai-chat".to_string()]);
        assert_eq!(
            l.const_overrides,
            vec![
                ("模型API".to_string(), "native:ai-chat".to_string()),
                ("模型Key".to_string(), "native:settings".to_string()),
                ("模型名称".to_string(), "native:settings".to_string()),
            ]
        );
    }

    #[test]
    fn rejects_unknown_top_level() {
        assert!(parse("schema: kotera.native-plugins-input/v2\nplugins:\n  - id: a\n    enabled: true\nextra: 1\n").is_err());
    }

    #[test]
    fn rejects_missing_enabled() {
        assert!(parse("schema: kotera.native-plugins-input/v2\nplugins:\n  - id: a\n").is_err());
    }

    #[test]
    fn rejects_duplicate_override_across_enabled() {
        let t = "schema: kotera.native-plugins-input/v2\nplugins:\n  - id: a\n    enabled: true\n    constOverrides:\n      K: 'v'\n  - id: b\n    enabled: true\n    constOverrides:\n      K: 'w'\n";
        assert!(parse(t).is_err());
    }

    /// 真账本必须可解析：261220 语料把 `模型API`/`模型Key`/`模型名称` 由 `#DIMS CONST`
    /// 改为 `#DIMS GLOBAL SAVEDATA`（`AI返回参数.ERH:13-15`），编译期常量覆盖已无目标并撤空；
    /// 与 `devtools/test_native_plugins.py` 的「ai-chat constOverrides retired」同口径。
    /// 启用账本仍只有 `ai-chat` 一个插件。
    #[test]
    fn repo_ledger_matches_baseline_extras() {
        let repo = Path::new(env!("CARGO_MANIFEST_DIR")).join("../..");
        let l = load(&repo).expect("仓库账本应可解析");
        assert_eq!(l.enabled_ids, vec!["ai-chat".to_string()]);
        assert!(
            l.const_overrides.is_empty(),
            "261220 已撤空 constOverrides，实际: {:?}",
            l.const_overrides
        );
    }
}

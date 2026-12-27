//! ERB 整体禁载策略 + 清单解析（Rust 侧镜像）。
//!
//! 语义唯一权威（Kotlin 腿）：
//! - `core-vm/src/commonMain/kotlin/com/kotera/port/core/policy/ErbPatchPolicy.kt:32-67`
//!   （`normalize` / `isErbScript` / `ownerOf` / `isExcluded`）；
//! - `tools/erbcc/src/main/kotlin/com/kotera/port/erbcc/Main.kt:285-340`
//!   （两档禁载清单的解析与「不得命中已启用插件路径」互斥闸）。
//!
//! 规则语法：每行一条相对 ERB 根的路径；`#` 与空行是注释；`/` 结尾 = 目录前缀
//! （目录边界），否则 = 精确文件路径；判定大小写不敏感，只对 `.erb` 生效（`.ERH` 不排除）。

use std::path::Path;

use crate::types::{kotlin_path_text, ErbccError, Outcome};

/// `ErbPatchPolicy.normalize`：`\` → `/`，去掉前导 `./` 一次与所有前导 `/`。
pub fn normalize(rel_path: &str) -> String {
    let s = rel_path.replace('\\', "/");
    let s = s.strip_prefix("./").unwrap_or(&s).to_string();
    s.trim_start_matches('/').to_string()
}

/// `ErbPatchPolicy.isErbScript`：只对 `.erb` 生效。
pub fn is_erb_script(rel_path: &str) -> bool {
    normalize(rel_path).to_lowercase().ends_with(".erb")
}

/// `ErbPatchPolicy.ownerOf`：命中该路径的规则（原样返回规则串）；未命中 / 非 `.erb` ⇒ None。
pub fn owner_of<'a>(rel_path: &str, rules: &'a [String]) -> Option<&'a str> {
    if rules.is_empty() || !is_erb_script(rel_path) {
        return None;
    }
    let rel = normalize(rel_path).to_lowercase();
    rules.iter().find(|raw| {
        let r = normalize(raw).to_lowercase();
        if r.ends_with('/') {
            rel.starts_with(&r)
        } else {
            rel == r
        }
    }).map(|s| s.as_str())
}

/// `ErbPatchPolicy.isExcluded`。
pub fn is_excluded(rel_path: &str, rules: &[String]) -> bool {
    owner_of(rel_path, rules).is_some()
}

/// `Main.kt:285-299` `parseErbDisableRules` 的 Rust 版：
/// 校验 + 打 `[$label] 清单 $path：N 条规则` 到 stderr。返回原文规则（trim 后）。
pub fn parse_disable_rules(path: &Path, label: &str) -> Outcome<Vec<String>> {
    if !path.is_file() {
        return Err(ErbccError::Usage(format!(
            "{label} 清单不是文件：{}",
            kotlin_path_text(&path.to_string_lossy())
        )));
    }
    let text = std::fs::read_to_string(path)
        .map_err(|e| ErbccError::Io(format!("读 {label} 清单 {} 失败: {e}", path.display())))?;
    let mut rules = Vec::new();
    for raw in text.lines() {
        let t = raw.trim();
        if t.is_empty() || t.starts_with('#') {
            continue;
        }
        rules.push(t.to_string());
    }
    for raw in &rules {
        if raw.starts_with('/') || raw.starts_with("./") {
            return Err(ErbccError::Usage(format!(
                "{label} 规则必须是相对 ERB 根（去掉前导 '/' 或 './'）：{raw}"
            )));
        }
        if raw.contains('\\') {
            return Err(ErbccError::Usage(format!(
                "{label} 规则用 '/' 分隔，不许反斜杠：{raw}"
            )));
        }
        if raw.split('/').any(|seg| seg == "..") {
            return Err(ErbccError::Usage(format!("{label} 规则不许含 '..'：{raw}")));
        }
    }
    eprintln!(
        "[{label}] 清单 {}：{} 条规则",
        kotlin_path_text(&path.to_string_lossy()),
        rules.len()
    );
    Ok(rules)
}

/// `Main.kt:310-340` `rejectEnabledPluginConflicts`：
/// 两档禁载清单都不得覆盖**已启用插件**拥有的路径（命中即退出码 2）。
pub fn reject_enabled_plugin_conflicts(
    rules: &[String],
    enabled_prefixes: &[String],
    file: &Path,
    label: &str,
) -> Outcome<()> {
    if enabled_prefixes.is_empty() {
        return Ok(());
    }
    for raw in rules {
        let rule = normalize(raw).to_lowercase();
        let rule_is_dir = rule.ends_with('/');
        let hit = enabled_prefixes.iter().find(|owned| {
            let p = normalize(owned).to_lowercase();
            let owned_is_dir = p.ends_with('/');
            if !rule_is_dir {
                if owned_is_dir {
                    rule.starts_with(&p)
                } else {
                    rule == p
                }
            } else if owned_is_dir {
                rule.starts_with(&p) || p.starts_with(&rule)
            } else {
                p.starts_with(&rule)
            }
        });
        if let Some(hit) = hit {
            return Err(ErbccError::Usage(format!(
                "{label} 清单 {} 的规则「{raw}」命中已启用插件拥有的路径「{hit}」。\
                 插件的启停只由账本 specs/native-plugins.input.yaml 的 enabled 决定，\
                 该清单只写非插件补丁；要禁这个插件请把账本改成 enabled: false 后重新生成。",
                kotlin_path_text(&file.to_string_lossy())
            )));
        }
    }
    Ok(())
}

/// `ErbDisablePlan.allRules`：三源拼接后按 `normalize(raw).lowercase()` 去重（保持首次出现序）。
pub fn merge_rules(derived: &[String], pending: &[String], permanent: &[String]) -> Vec<String> {
    let mut seen: Vec<String> = Vec::new();
    let mut out: Vec<String> = Vec::new();
    for raw in derived.iter().chain(pending.iter()).chain(permanent.iter()) {
        let key = normalize(raw).to_lowercase();
        if seen.iter().any(|k| *k == key) {
            continue;
        }
        seen.push(key);
        out.push(raw.clone());
    }
    out
}

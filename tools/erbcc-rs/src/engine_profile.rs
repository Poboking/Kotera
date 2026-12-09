//! 目标引擎档位（`--engine-profile`）—— Kotlin `EngineProfiles` / `EngineProfileView` 的 Rust 腿。
//!
//! ## 数据来源
//!
//! 名单**不写在本文件里**，只读 [`PROFILE_TSV`]（`include_str!`）。那份 TSV 是生成物：
//!
//! ```text
//! specs/engine-profiles.input.yaml + reference/*.cs
//!   ── Kotera/devtools/gen_engine_profiles.py ──▶
//! core-vm/.../compat/EngineProfileData.kt          （Kotlin 权威生成物）
//!   ── Kotera/devtools/gen_engine_profile_rs.py ──▶
//! tools/erbcc-rs/data/engine-profiles.tsv          （本文件读的那份）
//! ```
//!
//! 为什么不直接在 Rust 里重算名单：上游权威要吃 `<ERATW_ROOT>/reference/` 下的 C# 参考树，
//! 那玩意儿只在生成机上；Rust 腿的构建、CI、第三方复现都拿不到。抄一份名单进 Rust 源码
//! 就是造第二真源，漏项时只表现为「查不到」而不报错（AGENTS §5）。
//! `gen_engine_profile_rs.py --check` 是这条链的闸：Kotlin 生成物动了而 TSV 没重出即红。
//!
//! ## 语义：档位做什么
//!
//! Kotlin 侧（`EngineProfileView` / `CorpusCompile.kt:522-529`）有三处生效：
//!
//! 1. **行首命令面**：行首标识符不在「命令 ∪ 函数 ∪ PORT_EXTENSIONS ∪ 结构码」内，
//!    且该行不是赋值两段式 ⇒ 解析失败（毒化切片 → strict 拒落盘）；
//! 2. **函数面**：调用名不在「本档声明 ∪ PORT_EXTENSIONS」内 ⇒ 走既有的
//!    「未定义的函数」同一条错误路径（`EngineSurface` 的 KDoc：**不许**新造门控专属文案）；
//! 3. **方言面**：字符串比较口径 / `NAME`-族关键字路由（本模块只把这三串读进来，
//!    消费点见 [`Target::string_compare`] 等字段的 KDoc）。
//!
//! Rust 腿的落地方式见 [`crate::stmt::FunctionTables::filtered_for`]：把语句表与内建函数表
//! 按档位**过滤成一张窄表**，让既有分派器自然落到「查不到 ⇒ 走原错误路径」——
//! 与 Kotlin 的「查表前先判可见性、不可见返回 null」同一判决，且不新增任何文案分支。
//!
//! 关键不变量（Kotlin `CorpusCompile.kt:606-613` 的等价物）：`__NULL__` / `SET` / `METHOD`
//! 是**结构码**，任何档位都保留 —— 它们不是任何引擎的「能力」，是编译器的语句骨架。

use std::collections::BTreeSet;
use std::sync::OnceLock;

/// 档位数据表（生成物，勿手改；见模块 KDoc）。
pub const PROFILE_TSV: &str =
    include_str!(concat!(env!("CARGO_MANIFEST_DIR"), "/data/engine-profiles.tsv"));

/// 结构码：任何档位都保留的语句骨架（Kotlin `EngineProfiles.legalStatementNames` 的显式三项）。
pub const STRUCTURAL_COMMANDS: [&str; 3] = ["__NULL__", "SET", "METHOD"];

/// 一个档位的身份 + 方言口径（TSV 的 `target` 行）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    /// `--engine-profile` 的取值（`v24_1824` / `em_ee_1824_v22` / `snake_4981`）。
    pub profile_id: String,
    /// 引擎标识（`v24` / `em_ee` / `snake`）。
    pub engine: String,
    /// 版本串（`1824+v24` …）。
    pub version: String,
    /// 族名（`V24_1824` …；与 Kotlin `EngineFamily` 同名，供日志/报告面使用）。
    pub family: String,
    /// 字符串比较方言：`FIXED`（固定口径）| `LEGACY_BOTH_LT`（v24 老口径）。
    pub string_compare: String,
    /// `NAME` 族关键字路由：`NAME_CALLNAME_ONLY` | `WITH_NICKNAME_MASTERNAME`。
    pub nickname_keywords: String,
    /// `MASTERNAME` 归属：`INCLUDED` | `EXCLUDED`。
    pub relation_mastername: String,
}

/// 一个档位的名字面（`target` 之外的全部行，按 profile 归组）。
#[derive(Debug, Clone)]
pub struct Profile {
    pub target: Target,
    /// 本档声明**可见**的函数名（已并入 `port` 段；大写口径）。
    pub functions: BTreeSet<String>,
    /// 本档声明**合法**的行首命令名（大写口径）。
    pub commands: BTreeSet<String>,
}

impl Profile {
    /// 本档的函数面是否可见（大小写不敏感，含 PORT_EXTENSIONS）。
    ///
    /// 对应 Kotlin `EngineSurface.builtinVisible`：可见 = `functionsOf(family) ∪ PORT_EXTENSIONS`。
    /// 与注册表取交集那一步由调用方在**窄表**上自然完成（表里只有已实装的名字）。
    pub fn function_visible(&self, name: &str) -> bool {
        let up = name.to_uppercase();
        self.functions.contains(&up)
    }

    /// 本档的行首是否合法（命令 ∪ 函数 ∪ 结构码；PORT_EXTENSIONS 已在 `functions` 内）。
    ///
    /// 对应 Kotlin `CorpusCompile.kt:610-613` 的 `allowedHead`：基集之外还要并入语料内的
    /// 用户 `#FUNCTION` 方法名（那一步由调用方补，本方法只管引擎侧名单）。
    pub fn head_allowed(&self, name: &str) -> bool {
        let up = name.to_uppercase();
        self.commands.contains(&up)
            || self.functions.contains(&up)
            || STRUCTURAL_COMMANDS.contains(&up.as_str())
    }
}

/// 解析好的全量档位表（进程内只解析一次）。
#[derive(Debug, Default)]
pub struct Profiles {
    pub targets: Vec<Target>,
    pub list: Vec<Profile>,
}

impl Profiles {
    /// 按 profileId 取档位（大小写敏感 —— CLI 参数就是全小写 id，与 Kotlin 一致）。
    pub fn get(&self, profile_id: &str) -> Option<&Profile> {
        self.list.iter().find(|p| p.target.profile_id == profile_id)
    }

    /// 未知 profileId 的 stderr 报错正文（逐字照 Kotlin `EngineProfileView.unknownProfileMessage`，
    /// 不含 `错误: ` 前缀 —— 前缀由 `cli::run` 的 `err()` 同款逻辑加）。
    pub fn unknown_profile_message(&self, profile_id: &str) -> String {
        let mut s = format!("未知的 --engine-profile 档位: '{profile_id}'（支持表:）");
        for t in &self.targets {
            s.push_str(&format!(
                "\n  {}  （engine={}  version={}）",
                t.profile_id, t.engine, t.version
            ));
        }
        s
    }
}

static PARSED: OnceLock<Profiles> = OnceLock::new();

/// 本轮编译生效的档位（进程级，与 `crate::expr::set_keyword_tables` 同一形态）。
///
/// 为什么走进程级而不是逐层传参：档位在**两个互不相邻**的深处生效（语句层
/// [`crate::stmt::StmtParser`] 的行首分派、表达式层 [`crate::expr::LooseTables`] 的函数面），
/// 而两者都在 `family::collect_impl` 的下游、由它统一构造。本 crate 的既有做法（关键字表）
/// 就是把这种「编译期全局只读配置」装成进程级单例，这里沿用同一形态，省掉 6 处签名改动。
///
/// 缺省 = `None`（零过滤，I7：不带 `--engine-profile` 的产物逐字节不变）。
static ACTIVE: OnceLock<Option<&'static Profile>> = OnceLock::new();

/// 装载本轮档位（编译入口调一次）。重复装载同一档位是幂等；装载不同档位是**用法错误**
/// —— 同一进程里混两档等于让一半语句按档位、一半不按，产物既不可复现也不可解释。
pub fn install(profile: Option<&'static Profile>) -> Result<(), String> {
    match ACTIVE.set(profile) {
        Ok(()) => Ok(()),
        Err(existing) => {
            let a = existing.map(|p| p.target.profile_id.as_str());
            let b = profile.map(|p| p.target.profile_id.as_str());
            if a == b {
                Ok(())
            } else {
                Err(format!(
                    "进程内已装载档位 {:?}，不能改装 {:?}（档位是整轮编译的全局只读配置）",
                    a, b
                ))
            }
        }
    }
}

/// 当前生效的档位；`None` = 零过滤（缺省，与不带 `--engine-profile` 时逐字节一致）。
pub fn active() -> Option<&'static Profile> {
    ACTIVE.get().copied().flatten()
}

/// 全量档位表（首次调用时解析 `PROFILE_TSV`；格式坏会 panic —— 生成物坏了是构建期缺陷，
/// 不是运行期可恢复错误，与随仓表 `funcodes.tsv` 的处置同口径）。
pub fn all() -> &'static Profiles {
    PARSED.get_or_init(|| parse(PROFILE_TSV).expect("data/engine-profiles.tsv 解析失败"))
}

/// 按 id 取档位；未知 id 返 `None`（CLI 层据此走参数错误 + 支持表）。
pub fn get(profile_id: &str) -> Option<&'static Profile> {
    all().get(profile_id)
}

/// TSV → [`Profiles`]。公开给单测：生成物形状漂移要能被闸逐字钉住。
pub fn parse(text: &str) -> Result<Profiles, String> {
    let mut out = Profiles::default();
    let mut ports: BTreeSet<String> = BTreeSet::new();
    // 先收 target 行与全部名字行，`port` 段要等所有 target 都在才知道该并给谁。
    let mut functions: Vec<(String, BTreeSet<String>)> = Vec::new();
    let mut commands: Vec<(String, BTreeSet<String>)> = Vec::new();
    let mut format_ok = false;
    for (i, raw) in text.lines().enumerate() {
        let line = raw.trim_end_matches('\r');
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#format ") {
            if rest.trim() != "erbcc-engine-profiles 1" {
                return Err(format!("engine-profiles 第 {} 行格式头不认识: {line}", i + 1));
            }
            format_ok = true;
            continue;
        }
        if line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split(' ').collect();
        match cols[0] {
            "target" if cols.len() == 8 => out.targets.push(Target {
                profile_id: cols[1].to_string(),
                engine: cols[2].to_string(),
                version: cols[3].to_string(),
                family: cols[4].to_string(),
                string_compare: cols[5].to_string(),
                nickname_keywords: cols[6].to_string(),
                relation_mastername: cols[7].to_string(),
            }),
            "function" if cols.len() == 3 => push_name(&mut functions, cols[1], cols[2])?,
            "command" if cols.len() == 3 => push_name(&mut commands, cols[1], cols[2])?,
            "port" if cols.len() == 2 => {
                ports.insert(cols[1].to_string());
            }
            _ => return Err(format!("engine-profiles 第 {} 行形状不认识: {line}", i + 1)),
        }
    }
    if !format_ok {
        return Err("engine-profiles 缺 `#format erbcc-engine-profiles 1` 头".into());
    }
    if out.targets.is_empty() {
        return Err("engine-profiles 没有任何 target 行".into());
    }
    for t in &out.targets {
        let id = &t.profile_id;
        let mut fn_set = functions
            .iter()
            .find(|(k, _)| k == id)
            .map(|(_, v)| v.clone())
            .ok_or_else(|| format!("档位 {id} 没有 function 段（生成物缺段？）"))?;
        fn_set.extend(ports.iter().cloned());
        let cmd_set = commands
            .iter()
            .find(|(k, _)| k == id)
            .map(|(_, v)| v.clone())
            .ok_or_else(|| format!("档位 {id} 没有 command 段（生成物缺段？）"))?;
        // 结构码**不要求**出现在生成物的命令段里：`__NULL__` / `SET` / `METHOD` 是编译器骨架，
        // 不是任何引擎的「能力」，Kotlin 侧由 `legalStatementNames` 显式并进合法集。
        // 这里同样在 [`Profile::head_allowed`] 里并，数据表里有没有都不影响判决。
        out.list.push(Profile {
            target: t.clone(),
            functions: fn_set,
            commands: cmd_set,
        });
    }
    Ok(out)
}

fn push_name(
    bucket: &mut Vec<(String, BTreeSet<String>)>,
    profile_id: &str,
    name: &str,
) -> Result<(), String> {
    if name.is_empty() || name != name.to_uppercase() {
        return Err(format!("名字段只收大写非空名，遇到 `{name}`"));
    }
    match bucket.iter_mut().find(|(k, _)| k == profile_id) {
        Some((_, set)) => {
            set.insert(name.to_string());
        }
        None => {
            bucket.push((profile_id.to_string(), [name.to_string()].into_iter().collect()));
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shipped_table_parses_into_three_profiles() {
        let p = all();
        assert_eq!(p.targets.len(), 3, "随仓表必须是三档");
        for id in ["snake_4981", "em_ee_1824_v22", "v24_1824"] {
            let prof = p.get(id).unwrap_or_else(|| panic!("缺档位 {id}"));
            assert!(prof.functions.len() > 100, "{id} 函数段太小");
            assert!(prof.commands.len() > 100, "{id} 命令段太小");
            for c in STRUCTURAL_COMMANDS {
                assert!(prof.head_allowed(c), "{id} 的行首集缺结构码 {c}");
            }
        }
    }

    #[test]
    fn v24_surface_is_strictly_narrower_than_snake() {
        let p = all();
        let snake = p.get("snake_4981").unwrap();
        let v24 = p.get("v24_1824").unwrap();
        // v24 缺 TRYCALLFORMF / UPDATECHECK 是 EraPorter 侧换档的直接动因（见 docs/RUST-CHAIN.md）。
        assert!(snake.commands.contains("TRYCALLFORMF"));
        assert!(!v24.commands.contains("TRYCALLFORMF"));
        assert!(snake.commands.contains("UPDATECHECK"));
        assert!(!v24.commands.contains("UPDATECHECK"));
        // 两档的命令面**不是**子集关系（v24 声明 OUTPUTLOG 而 snake 4.981 没有，
        // snake 侧另有 eraTW fork 独有的 SEQUENCEINPUT 等），所以只钉「共有面确实共有」
        // 与「v24 独有的那两个名字确实缺」。
        for c in ["PRINT", "ADDCHARA", "IF"] {
            assert!(snake.commands.contains(c) && v24.commands.contains(c), "共有命令 {c} 缺失");
        }
        assert!(v24.commands.contains("OUTPUTLOG") && !snake.commands.contains("OUTPUTLOG"));
    }

    #[test]
    fn port_extensions_are_visible_in_every_profile() {
        let p = all();
        for id in ["snake_4981", "em_ee_1824_v22", "v24_1824"] {
            let prof = p.get(id).unwrap();
            assert!(prof.function_visible("ENTITY_CREATE"), "{id} 看不到端口扩展");
            assert!(prof.function_visible("entity_create"), "{id} 大小写不敏感失效");
        }
    }

    #[test]
    fn unknown_profile_message_lists_support_table() {
        let msg = all().unknown_profile_message("nope");
        assert!(msg.starts_with("未知的 --engine-profile 档位: 'nope'（支持表:）"));
        assert_eq!(msg.lines().count(), 4, "支持表应是 1 行标题 + 3 行档位");
        assert!(msg.contains("snake_4981  （engine=snake  version=4.981）"));
    }

    #[test]
    fn structural_codes_are_allowed_even_when_absent_from_data() {
        let text = "#format erbcc-engine-profiles 1\n\
                    target t1 v24 1824+v24 V24_1824 LEGACY_BOTH_LT WITH_NICKNAME_MASTERNAME INCLUDED\n\
                    function t1 ABS\ncommand t1 PRINT\n";
        let p = parse(text).expect("结构码由代码并进合法集，数据表缺它不算坏");
        let prof = p.get("t1").unwrap();
        assert!(prof.head_allowed("SET"));
        assert!(prof.head_allowed("__NULL__"));
        assert!(prof.head_allowed("METHOD"));
        assert!(prof.head_allowed("PRINT"));
        assert!(prof.head_allowed("ABS"), "函数名在行首也合法（Kotlin allowedHead 口径）");
        assert!(!prof.head_allowed("SETBGIMAGE"), "未声明的命令不该放行");
    }

    #[test]
    fn parse_rejects_bad_format_header() {
        let err = parse("#format erbcc-engine-profiles 2\n").unwrap_err();
        assert!(err.contains("格式头"), "实际: {err}");
    }
}

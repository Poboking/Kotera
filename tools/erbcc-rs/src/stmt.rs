//! 语句层分派（CONTRACT-RUSTFULL §6.10 P2-2a）—— Kotlin `LineParser.parseCodeLine` 的 Rust 腿。
//!
//! 本模块只做 P2-2a 的「结构面」：四步分派的判定顺序、语句名 → `FunctionCode`、PRINT 后缀形态、
//! 参数原文切分（`splitArgs`）、以及空实参/非法分隔符/赋值两段式的错误位置。
//! 参数**树**（37 语句 × 47 标签的构建规则）是 P2-2b 的面，本模块刻意不建参数对象：
//! 因此 dump 里 `SET`（赋值）行的 `Argument.shape` 一律写 `-`，不拿未知当已知。
//!
//! 真源纪律（AGENTS §5）：语句名映射、内建方法名单、内建变量表一律从 `erdbc dump-funcodes`
//! 导出的 TSV 读（[`FunctionTables`]），代码里不许手抄一张并行的表 —— 手抄表漏项时只在
//! 具体语料行上表现为「查不到」，不会报错。

use std::collections::{BTreeMap, BTreeSet};

use crate::java_unicode_upper::uppercase_str;
use crate::lexer::{flag, CharStream, ErbLexer, LexEnd, LineKind, OperatorCode, TokKind};

/// `funcodes.tsv` 的一行 `code` 段。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CodeRow {
    pub ordinal: i32,
    pub name: String,
    /// `ArgType` 枚举名（`SP_SET` / `STR_NULLABLE` …）。
    pub arg_type: String,
    pub flag: i32,
    pub kind: String,
    /// `arg_type == "PRINT"` 时的后缀解析结果（装载期算一次）。
    ///
    /// PRINT 族占语料 40%（1.35M 行）：此前语句层与 family 层各 `PrintSpec::parse` 一次，
    /// 每次都要建 `CharStream`（两笔按行长分配）并逐字符吃后缀。码名集合只有二十来个，
    /// 结果按行缓存即可，两处都不再现场解析。
    pub print_spec: Option<PrintSpec>,
    /// `"print=" + spec.describe()` 的预格式化结果（`StmtRecord.extra` 原样使用）。
    pub print_extra: Option<String>,
}

/// `funcodes.tsv` 的一行 `var` 段（内建变量的解析期静态类型）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VarRow {
    pub key: String,
    pub name: String,
    pub ty: String,
    pub dimension: i32,
    pub char_data: bool,
    pub konst: bool,
}

/// 语句层用的三张表（均由 Kotlin 侧活实现导出）。
#[derive(Debug, Clone, Default)]
pub struct FunctionTables {
    rows: Vec<CodeRow>,
    by_name: BTreeMap<String, usize>,
    /// 规范名索引（`code` 段的 `name` 列）。`by_name` 只收录**语句文本**别名，
    /// 只在赋值行出现的码名（`SET`）不在其中 —— 参数构建层按语句码名查类型时必须走这里。
    by_code: BTreeMap<String, usize>,
    methods: BTreeSet<String>,
    vars: BTreeMap<String, VarRow>,
    /// 内建函数返回类型表（`func NAME TYPE CANRETFLOAT`），P2-2c 表达式层用。
    funcs: BTreeMap<String, (String, bool)>,
}

impl FunctionTables {
    pub fn from_tsv(text: &str) -> Result<Self, String> {
        let mut t = FunctionTables::default();
        for (lineno, raw) in text.lines().enumerate() {
            let line = raw.trim_end_matches('\r');
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let cols: Vec<&str> = line.split(' ').collect();
            let bad = |what: &str| format!("funcodes 第 {} 行{what}坏了: {}", lineno + 1, line);
            match cols[0] {
                "code" if cols.len() == 6 => {
                    let name = cols[2].to_string();
                    let arg_type = cols[3].to_string();
                    let print_spec =
                        if arg_type == "PRINT" { PrintSpec::parse(&name) } else { None };
                    let print_extra =
                        print_spec.as_ref().map(|s| format!("print={}", s.describe()));
                    t.rows.push(CodeRow {
                        ordinal: cols[1].parse().map_err(|_| bad(" ordinal "))?,
                        name: name.clone(),
                        arg_type,
                        flag: cols[4].parse().map_err(|_| bad(" flag "))?,
                        kind: cols[5].to_string(),
                        print_spec,
                        print_extra,
                    });
                    let idx = t.rows.len() - 1;
                    t.by_code.insert(name, idx);
                }
                "code" => return Err(bad(" 列数 ")),
                "byname" if cols.len() == 3 => {
                    let idx = t
                        .rows
                        .iter()
                        .position(|r| r.name == cols[2])
                        .ok_or_else(|| bad(" 未定义的 code "))?;
                    t.by_name.insert(cols[1].to_string(), idx);
                }
                "byname" => return Err(bad(" 列数 ")),
                "method" if cols.len() == 2 => {
                    t.methods.insert(cols[1].to_string());
                }
                "method" => return Err(bad(" 列数 ")),
                "var" if cols.len() == 7 => {
                    t.vars.insert(
                        cols[1].to_string(),
                        VarRow {
                            key: cols[1].to_string(),
                            name: cols[2].to_string(),
                            ty: cols[3].to_string(),
                            dimension: cols[4].parse().map_err(|_| bad(" dimension "))?,
                            char_data: cols[5] == "1",
                            konst: cols[6] == "1",
                        },
                    );
                }
                "var" => return Err(bad(" 列数 ")),
                "func" if cols.len() == 4 => {
                    t.funcs.insert(cols[1].to_string(), (cols[2].to_string(), cols[3] == "1"));
                }
                "func" => return Err(bad(" 列数 ")),
                other => return Err(format!("funcodes 第 {} 行未知段: {}", lineno + 1, other)),
            }
        }
        Ok(t)
    }

    pub fn codes(&self) -> &[CodeRow] {
        &self.rows
    }

    pub fn code_of(&self, name: &str) -> Option<&CodeRow> {
        self.by_name.get(name).map(|&i| &self.rows[i])
    }

    /// 语句码**规范名** → 行（不查语句文本别名表）。
    ///
    /// `SET` 没有语句文本形态（赋值行由两段式分派，`LineParser.kt:213-214`），
    /// `by_name` 里因此没有它；参数构建层要拿 `FunctionCode.argType` 就只能按规范名查
    /// （对照 Kotlin 侧直接读 `probe.code.argType`，不经名字表）。
    pub fn code_by_name(&self, name: &str) -> Option<&CodeRow> {
        self.by_code.get(name).map(|&i| &self.rows[i])
    }

    pub fn has_method(&self, name: &str) -> bool {
        self.methods.contains(name)
    }

    pub fn var_of(&self, key: &str) -> Option<&VarRow> {
        self.vars.get(key)
    }

    /// 内建变量全表（键为大写名）。
    pub fn var_rows(&self) -> &BTreeMap<String, VarRow> {
        &self.vars
    }

    /// 内建函数全表（键为大写名；值 = (返回类型, canReturnFloat)）。
    pub fn func_rows(&self) -> &BTreeMap<String, (String, bool)> {
        &self.funcs
    }

    /// 内建方法名全集。
    pub fn method_names(&self) -> &BTreeSet<String> {
        &self.methods
    }

}

/// 一行语句的**分派面**观测值（P2-2a 对拍面；不含参数树）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StmtRecord {
    /// 语句类名（`AssignStmt` / `IfStmt` / `InstructionStmt` …）。
    ///
    /// `&'static str`：全部取值来自 [`instruction_class`] 的静态表或字面量，语料 3.3M 行
    /// 逐行 `to_string()` 曾是纯浪费（每条一次分配 + 释放）。
    pub class: &'static str,
    /// `FunctionCode` 名（标签/`#` 行为 `__NULL__`）。
    pub code: String,
    /// 参数原文（`splitArgs` 结果；`VARI`/`VARS` 为名之后全部字符；自增减行空串）。
    pub arg_text: String,
    /// 分派层可见的特化字段（`op=` / `print=` / `label=` / `-`）。
    pub extra: String,
    /// 赋值目标词列的**源文本**（`SET` 与自增减行；其余行为空串）。
    ///
    /// 生产侧是两段式：`Analyse(…, LexEndWith.Operator)` 截出 `destTokens`，再由
    /// `ReadAssignmentOperator` 读运算符（`LineParser.kt:346-394`，spec
    /// `LogicalLineParser.cs:536-556`）。左值的类型与下标全落在这一段里，
    /// 只留 `arg_text`（运算符之后）等于把 `SET` 的左值整个丢掉 —— 参数构建层
    /// （`ArgBuilders.set`，`ArgBuilders.kt:1770-1780`）没有左值就恒报「赋值语句缺少左值」。
    pub dest_text: String,
}

/// 语句解析失败（与 Kotlin `StmtParseException` 同口径）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StmtError {
    pub line: i32,
    pub col: i32,
    pub name: String,
    pub message: String,
}

impl StmtError {
    fn new(line: i32, col: i32, name: impl Into<String>, message: impl Into<String>) -> Self {
        Self { line, col, name: name.into(), message: message.into() }
    }
}

/// `PrintSpec.parse` 的可观测投影（Kotlin `PrintSpec`）。
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct PrintSpec {
    pub code: String,
    pub arg_type: String,
    pub is_line_end: bool,
    pub is_single: bool,
    pub is_v: bool,
    pub is_s: bool,
    pub is_forms: bool,
    pub is_c: bool,
    pub is_lc: bool,
    pub is_k: bool,
    pub is_d: bool,
    pub is_n: bool,
    pub flag: i32,
}

impl PrintSpec {
    /// Kotlin `PrintSpec.parse` 逐行对齐：名字后缀逐段吃掉，任何残余字符都判失败（原版 ExeEE）。
    pub fn parse(code: &str) -> Option<PrintSpec> {
        if !code.starts_with("PRINT") {
            return None;
        }
        let mut st = CharStream::new(code);
        let mut flag = 8192;
        st.jump(5);
        let mut is_single = false;
        let mut is_v = false;
        let mut is_s = false;
        let mut is_forms = false;
        let arg_type;
        if st.current_equal_to("SINGLE") {
            flag |= 1026;
            is_single = true;
            st.jump(6);
        }
        if st.current_equal_to("V") {
            arg_type = "SP_PRINTV";
            is_v = true;
            st.jump(1);
        } else if st.current_equal_to("S") {
            arg_type = "STR_EXPRESSION";
            is_s = true;
            st.jump(1);
        } else if st.current_equal_to("FORMS") {
            arg_type = "STR_EXPRESSION";
            is_forms = true;
            st.jump(5);
        } else if st.current_equal_to("FORM") {
            arg_type = "FORM_STR_NULLABLE";
            st.jump(4);
        } else {
            arg_type = "STR_NULLABLE";
        }
        let mut is_lc = false;
        let mut is_c = false;
        if st.current_equal_to("LC") {
            flag |= 2;
            is_lc = true;
            st.jump(2);
        } else if st.current_equal_to("C") {
            if code == "PRINTFORMC" {
                flag |= 2;
            }
            is_c = true;
            st.jump(1);
        }
        let mut is_k = false;
        if st.current_equal_to("K") {
            flag |= 4098;
            is_k = true;
            st.jump(1);
        }
        let mut is_d = false;
        if st.current_equal_to("D") {
            flag |= 2050;
            is_d = true;
            st.jump(1);
        }
        let mut is_line_end = true;
        let mut is_n = false;
        if st.current_equal_to("N") {
            is_line_end = false;
            is_n = true;
            flag |= 512;
            st.jump(1);
        }
        if st.current_equal_to("L") {
            flag |= 256;
            flag |= 4;
            st.jump(1);
        } else if st.current_equal_to("W") {
            flag |= 768;
            st.jump(1);
        } else {
            flag |= 4;
        }
        if !st.eos() {
            return None;
        }
        Some(PrintSpec {
            code: code.to_string(),
            arg_type: arg_type.to_string(),
            is_line_end,
            is_single,
            is_v,
            is_s,
            is_forms,
            is_c,
            is_lc,
            is_k,
            is_d,
            is_n,
            flag,
        })
    }

    pub fn describe(&self) -> String {
        format!(
            "{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}",
            self.arg_type,
            if self.is_line_end { "LF" } else { "NO-LF" },
            if self.is_single { "SINGLE" } else { "-" },
            if self.is_v { "V" } else { "-" },
            if self.is_s { "S" } else { "-" },
            if self.is_forms { "FORMS" } else { "-" },
            if self.is_c { "C" } else { "-" },
            if self.is_lc { "LC" } else { "-" },
            if self.is_k { "K" } else { "-" },
            if self.is_d { "D" } else { "-" },
            if self.is_n { "N" } else { "-" },
            self.flag,
        )
    }
}

/// `LexOperatorCode` → 表达式层 `OperatorCode` 枚举名（Kotlin `toExprOperator` + `fromCSharpName`）。
pub fn expr_operator_name(op: OperatorCode) -> Option<&'static str> {
    Some(match op {
        OperatorCode::Plus => "PLUS",
        OperatorCode::Minus => "MINUS",
        OperatorCode::Mult => "MULT",
        OperatorCode::Div => "DIV",
        OperatorCode::Mod => "MOD",
        OperatorCode::Equal => "EQUAL",
        OperatorCode::Greater => "GREATER",
        OperatorCode::Less => "LESS",
        OperatorCode::GreaterEqual => "GREATER_EQUAL",
        OperatorCode::LessEqual => "LESS_EQUAL",
        OperatorCode::NotEqual => "NOT_EQUAL",
        OperatorCode::Increment => "INCREMENT",
        OperatorCode::Decrement => "DECREMENT",
        OperatorCode::And => "AND",
        OperatorCode::Or => "OR",
        OperatorCode::Xor => "XOR",
        OperatorCode::Nand => "NAND",
        OperatorCode::Nor => "NOR",
        OperatorCode::BitAnd => "BIT_AND",
        OperatorCode::BitOr => "BIT_OR",
        OperatorCode::BitXor => "BIT_XOR",
        OperatorCode::Not => "NOT",
        OperatorCode::BitNot => "BIT_NOT",
        OperatorCode::RightShift => "RIGHT_SHIFT",
        OperatorCode::LeftShift => "LEFT_SHIFT",
        OperatorCode::TernaryA => "TERNARY_A",
        OperatorCode::TernaryB => "TERNARY_B",
        OperatorCode::Assignment => "ASSIGNMENT",
        OperatorCode::AssignmentStr => "ASSIGNMENT_STR",
        OperatorCode::Null => return None,
    })
}

/// 分派器：只持有表与词法器（无符号层、无参数构建器 —— 那是 P2-2b 的面）。
pub struct StmtParser<'a> {
    tables: &'a FunctionTables,
    lexer: ErbLexer,
    use_scoped_variable_instruction: bool,
    system_allow_full_space: bool,
    /// 用户 `#FUNCTION` 方法名集合（大写；Kotlin `SymbolTable.methods`，
    /// `ParseSupport.kt:157-159` 的 `declareMethod` + `:183` 的 `isUserMethod`）。
    /// `None` = 不做用户方法识别（既有调用点行为不变）；`Some(set)` 时行首标识符命中即
    /// 分类为 `MethodStmt`（`LineParser.kt:211` 的 `resolver.isUserMethod(first)`）。
    user_methods: Option<&'a BTreeSet<String>>,
    /// 档位门控的**追加放行集**（不影响 METHOD 分类，只影响「行首合不合法」这一步）。
    ///
    /// Kotlin `CorpusCompile.kt:610-613` 的 `allowedHead` 除了引擎名单，还要并入
    /// `scan.funcTypes.keys`（= 语料内**全部**用户函数名，含 `#FUNCTIONF`/`#FUNCTIONS`）。
    /// 这与 [`Self::user_methods`] 不是一回事：后者只装 `#FUNCTION` 且会改变分派结果，
    /// 这里只用来「别把语料自己的函数调用行判成非法行首」。
    head_extras: Option<&'a BTreeSet<String>>,
}

impl<'a> StmtParser<'a> {
    /// 缺省口径 = **Kotlin StmtParseConfig 的出厂值**（ParseSupport.kt:74
    /// useScopedVariableInstruction: Boolean = true）。
    ///
    /// 为什么不跟随 setting.json：Kotlin 编译腿（CorpusCompile.kt:741 的
    /// LineParser(CompileResolver(scan), …)）**不传** stmtConfig，解析期永远是默认 true；
    /// setting.json 的 UseScopedVariableInstruction 只在**运行期**生效（core-vm 的
    /// ScopedVariableSwitch，eraFL 语料 191 文件 1,450 处 VARI/VARS 就靠它）。
    /// Rust 侧此前取 false，与 Kotlin 编译腿相反 ⇒ eraFL(em_ee) 1,018 个切片在
    /// VARI/VARS 行被拒、Kotlin 全过（四件套因此不可能相等）。dump 探针
    /// （cmd/argdump.rs / cmd/exprdump.rs / 本文件单测）按 Kotlin DumpStmt.kt:126 的口径
    /// **显式** with_scoped_variables(false)，不受本缺省值影响。
    pub fn new(tables: &'a FunctionTables) -> Self {
        Self {
            tables,
            lexer: ErbLexer::new(crate::lexer::LexerConfig::default()),
            use_scoped_variable_instruction: true,
            system_allow_full_space: true,
            user_methods: None,
            head_extras: None,
        }
    }

    pub fn with_scoped_variables(mut self, enabled: bool) -> Self {
        self.use_scoped_variable_instruction = enabled;
        self
    }

    /// 注入用户 `#FUNCTION` 方法名全集（大写），开启语句位用户方法调用分类。
    pub fn with_user_methods(mut self, methods: &'a BTreeSet<String>) -> Self {
        self.user_methods = Some(methods);
        self
    }

    /// 注入档位门控的追加放行集（语料内用户函数名；语义见 [`Self::head_extras`] 的 KDoc）。
    pub fn with_head_extras(mut self, names: &'a BTreeSet<String>) -> Self {
        self.head_extras = Some(names);
        self
    }

    /// 换一份词法配置，并让「指令名后的分隔符」跟着 `system_allow_full_space` 走
    /// （spec: `LogicalLineParser.cs:517-522`：全角空格只有在 `Config.SystemAllowFullSpace`
    /// 为真时才算分隔符）。
    ///
    /// 配置来源见 [`crate::config`]；缺省仍是 `LexerConfig::default()`（出厂值），
    /// 所以既有调用点的行为不变 —— 只有显式给了 `--emuera-config` / `--game-root`
    /// 的 dump 命令才吃磁盘配置。
    pub fn with_lexer_config(mut self, config: crate::lexer::LexerConfig) -> Self {
        self.system_allow_full_space = config.system_allow_full_space;
        self.lexer = ErbLexer::new(config);
        self
    }

    /// 逻辑行入口（Kotlin `parseLogicalLine`）：CODE 行走 [`Self::parse_code_line`]，
    /// 标签/`#` 行只做类名与语句码投影（形参/尺寸校验属语句层细节，P2-2b 再对齐）。
    pub fn parse_logical_line(
        &self,
        content: &str,
        kind: LineKind,
        line_no: i32,
    ) -> Result<StmtRecord, StmtError> {
        match kind {
            LineKind::Code => self.parse_code_line(content, line_no),
            LineKind::FunctionLabel | LineKind::GotoLabel => {
                let is_function = matches!(kind, LineKind::FunctionLabel);
                Ok(StmtRecord {
                    class: if is_function { "FuncLabelStmt" } else { "GotoLabelStmt" },
                    code: "__NULL__".to_string(),
                    arg_text: String::new(),
                    extra: "-".to_string(),
                    dest_text: String::new(),
                })
            }
            LineKind::Sharp => Ok(StmtRecord {
                class: "SharpStmt",
                code: "__NULL__".to_string(),
                arg_text: String::new(),
                extra: "-".to_string(),
                dest_text: String::new(),
            }),
        }
    }

    /// Kotlin `LineParser.parseCodeLine` 的四步分派。
    pub fn parse_code_line(&self, text: &str, line_no: i32) -> Result<StmtRecord, StmtError> {
        let content = text.trim_start_matches([' ', '\t']);
        if content.is_empty() {
            return Err(StmtError::new(line_no, 0, "", "空行"));
        }
        // 1. +/- 开头 —— 只允许 ++/--
        if content.starts_with('+') || content.starts_with('-') {
            return self.parse_increment_line(content, line_no);
        }
        // 2. 行首标识符
        //    只为首个标识符建 CharStream 会把整行 collect 成 Vec<char>+u16 偏移（每行两次分配），
        //    这里直接按 `is_identifier_terminator` 扫前缀，结果与
        //    `read_first_identifier(CharStream::new(content))` 逐字节一致（列号恒 0）。
        let first_end = content
            .char_indices()
            .find(|(_, c)| crate::lexer::is_identifier_terminator(*c))
            .map(|(i, _)| i)
            .unwrap_or(content.len());
        if first_end == 0 {
            return Err(StmtError::new(line_no, 0, "", "不正な文字で行が始まっています"));
        }
        let first = &content[..first_end];
        let name_end = first.len();
        let upper = uppercase_str(first);
        // `--engine-profile` 的行首门控（Kotlin `CorpusCompile.kt:875-914` 的预识别判决，
        // 这里是同一判决的**内联形态**）：行首名不在「命令 ∪ 函数 ∪ 端口扩展 ∪ 结构码」内，
        // 就不再当命令/方法分派，直接落到第 4 步赋值两段式 —— 读得出赋值运算符 ⇒ 合法赋值行，
        // 读不出 ⇒ 由 [`Self::parse_assignment_line`] 报解析失败（与 Kotlin 毒化切片同一行）。
        //
        // 门控只挡「命令/方法」这两条分派腿，不挡赋值：官方引擎从来没有「行首白名单拒绝赋值行」
        // 这回事（`LogicalLineParser.cs:530-556` 的非命令行首一律先按赋值试）。
        //
        // 追加放行：语料自己的用户函数名。Kotlin 的 `allowedHead` 是「引擎名单 ∪
        // `scan.funcTypes.keys`」（`CorpusCompile.kt:610-613`），漏了这一步就会把
        // `GET_KOJO_IMAGE_FACE(...)` 这类裸调用行判成非法行首 —— 实测在 eratohoymaem 上
        // 多挡掉 3 个切片（`D_L_CALL.ERB` / `create_night_event_map.ERB` 的注册函数），
        // 而 Kotlin 同档位下那 3 个切片是能编过的。
        let user_head = self.user_methods.map(|s| s.contains(&upper)).unwrap_or(false)
            || self.head_extras.map(|s| s.contains(&upper)).unwrap_or(false);
        let head_allowed = match crate::engine_profile::active() {
            Some(p) => p.head_allowed(&upper) || user_head,
            None => true,
        };
        if head_allowed {
            if let Some(code) = self.tables.code_of(&upper) {
                return self.parse_instruction_line(code, first, content, name_end, line_no);
            }
            // 3. 内建方法名 → METHOD
            if self.tables.has_method(&upper) {
                let arg_text = self.split_args(content, name_end, line_no, &first)?;
                return Ok(StmtRecord {
                    class: "MethodStmt",
                    code: "METHOD".to_string(),
                    arg_text,
                    extra: format!("label={}", first),
                    dest_text: String::new(),
                });
            }
            // 3b. 用户 `#FUNCTION` 方法名 → METHOD（`LineParser.kt:211`
            // `first in BuiltinSymbols.methods || resolver.isUserMethod(first)` 的第二支）。
            // 内建名已在步骤 3 先行返回，这里只接用户方法；未注入集合（`None`）时行为与旧版一致。
            if self.user_methods.map(|s| s.contains(&upper)).unwrap_or(false) {
                let arg_text = self.split_args(content, name_end, line_no, &first)?;
                return Ok(StmtRecord {
                    class: "MethodStmt",
                    code: "METHOD".to_string(),
                    arg_text,
                    extra: format!("label={}", first),
                    dest_text: String::new(),
                });
            }
        }
        // 4. 赋值两段式
        let rec = self.parse_assignment_line(content, line_no);
        // `--engine-report` 的数据面收点（Kotlin `CorpusCompile.kt:898-911` 同一判决位）：
        // 行首名不在目标档合法集内、且这行读不出赋值运算符 ⇒ 既不是命令也不是赋值，
        // 就是「目标档不认这个行首命令」。纯副作用，**不参与成败判定**（下面的 Err 照旧
        // 毒化切片），关闭态（未带 `--engine-report`）零开销。
        // 判据不是「行首不在本档合法集内」，而是「走到这里就说明三条腿全落空」：
        // 命令表（code_of）与内建方法表（has_method）都已 Miss、用户方法支也不命中，
        // 赋值两段式又读不出运算符 ⇒ 这行既不是命令、不是方法、也不是赋值。
        // 旧代码多挂了一条 !head_allowed，于是 head_allowed == true 却仍落空的行
        // （行首名在档位名单/方法表里，真实分派没接住）对 --engine-report 完全隐形：
        // unknownCommands 报 0，与真实失败集合不一致（诊断面缺陷，只记账、不参与成败）。
        if rec.is_err() {
            crate::engine_report::note_gated_command(&upper, line_no);
        }
        rec
    }

    fn parse_increment_line(&self, content: &str, line_no: i32) -> Result<StmtRecord, StmtError> {
        let tokens = match self.lexer.analyse(
            &mut CharStream::new(content),
            LexEnd::EoL,
            flag::NONE,
            line_no,
        ) {
            Ok(t) => t,
            Err(e) => return Err(StmtError::new(line_no, e.column, "", e.message)),
        };
        // Kotlin 判的是首 token 是否 `Token.Operator` 且 code ∈ {Increment, Decrement}；
        // Rust 的 `Token::op` 把枚举名（`"Increment"` / `"Decrement"`）存进 `text`（见
        // `lexer.rs` 的 `Token::op`），⇒ 等价判据是首 token 的 text 等于枚举名。
        // 不要比 `"++"`：`read_operator` 已经把两个 `+` 吞成一个 `OperatorCode::Increment`。
        let first_op_text = tokens.first().filter(|t| t.kind == TokKind::Op).map(|t| t.text.as_str());
        let is_inc = first_op_text == Some("Increment");
        let is_dec = first_op_text == Some("Decrement");
        if !is_inc && !is_dec {
            return Err(StmtError::new(
                line_no,
                0,
                "",
                if content.starts_with('+') { "行首为'+'但不是自增" } else { "行首为'-'但不是自减" },
            ));
        }
        // 自增减行的左值 = 运算符之后的全部字符（Kotlin `tokens.drop(1)`，
        // `LineParser.kt:232`）。`Increment` / `Decrement` 各吞两个字符（`read_operator`），
        // 首字符已由调用方判过 `+`/`-`，故源文本从第 2 个字符起。
        let dest_text = content.chars().skip(2).collect::<String>();
        Ok(StmtRecord {
            class: "AssignStmt",
            code: "SET".to_string(),
            arg_text: String::new(),
            extra: format!("op={}", if is_inc { "INCREMENT" } else { "DECREMENT" }),
            dest_text,
        })
    }

    fn parse_instruction_line(
        &self,
        code: &CodeRow,
        name: &str,
        content: &str,
        name_end: usize,
        line_no: i32,
    ) -> Result<StmtRecord, StmtError> {
        // VARI/VARS 门控先于参数切分（原版开关关闭时语句名解析即失败）。
        if !self.use_scoped_variable_instruction
            && (code.name == "VARI" || code.name == "VARS")
        {
            return Err(StmtError::new(
                line_no,
                0,
                name,
                "命令在当前设置下不可使用（UseScopedVariableInstruction 已禁用）",
            ));
        }
        // `VARI`/`VARS` 的参数原文是「名之后**全部**字符」（原版直接 Substring，不跳分隔符）。
        let is_var_decl = code.name == "VARI" || code.name == "VARS";
        let arg_text = if is_var_decl {
            content[name_end..].to_string()
        } else {
            self.split_args(content, name_end, line_no, name)?
        };
        let mut extra = "-".to_string();
        if code.arg_type == "PRINT" {
            if code.print_spec.is_none() {
                return Err(StmtError::new(line_no, 0, name, abnormal_print_text()));
            }
            extra = code.print_extra.clone().unwrap_or_default();
        }
        let class = if code.arg_type == "PRINT" {
            "PrintStmt"
        } else if is_var_decl {
            "VarDeclStmt"
        } else {
            instruction_class(&code.name)
        };
        Ok(StmtRecord {
            class,
            code: code.name.clone(),
            arg_text,
            extra,
            dest_text: String::new(),
        })
    }

    /// Kotlin `LineParser.splitArgs`：名后只看**一个**字符（`;` / 空格 / 制表符 / 允许时的全角空格）。
    fn split_args(
        &self,
        content: &str,
        name_end: usize,
        line_no: i32,
        name: &str,
    ) -> Result<String, StmtError> {
        let Some(c) = content[name_end..].chars().next() else {
            return Ok(String::new());
        };
        let is_sep = c == ';' || c == ' ' || c == '\t' || (c == '\u{3000}' && self.system_allow_full_space);
        if is_sep {
            return Ok(content[name_end + c.len_utf8()..].to_string());
        }
        Err(StmtError::new(
            line_no,
            name_end as i32,
            name,
            if c == '\u{3000}' {
                "指令后跟随全角空格，但 SystemAllowFullSpace 已关闭（原版提示要把该配置打开）".to_string()
            } else {
                format!("指令后跟随非法字符 '{c}'")
            },
        ))
    }

    fn parse_assignment_line(&self, content: &str, line_no: i32) -> Result<StmtRecord, StmtError> {
        let mut st = CharStream::new(content);
        if let Err(e) = self.lexer.analyse(&mut st, LexEnd::Operator, flag::NONE, line_no) {
            return Err(StmtError::new(line_no, e.column, "", e.message));
        }
        // analyse 已把指针停在运算符前（与 Kotlin 同一实现），继续读赋值运算符。
        // 左值 = 运算符之前的源文本（Kotlin 的 `destTokens` 就是这一次 `analyse` 的词列，
        // `LineParser.kt:346-350`）；指针按**字符**下标计，切片走 `head_chars`。
        let dest_end = st.pointer();
        let dest_text = head_chars(content, dest_end);
        let op = match self.lexer.read_assignment_operator(&mut st, line_no) {
            Ok(o) => o,
            Err(e) => {
                return Err(StmtError::new(
                    line_no,
                    e.column,
                    "",
                    format!("无法解释为赋值语句：{}", e.message),
                ))
            }
        };
        let effective = if op == OperatorCode::Equal {
            // 原版 level 0 提示「赋值请使用 '=' 而不是 '=='」（告警，不致命），照常按赋值执行。
            OperatorCode::Assignment
        } else {
            op
        };
        let name = expr_operator_name(effective).ok_or_else(|| {
            StmtError::new(line_no, 0, "", format!("不支持的赋值运算符 {effective:?}"))
        })?;
        let arg_text = slice_from_char(content, st.pointer());
        Ok(StmtRecord {
            class: "AssignStmt",
            code: "SET".to_string(),
            arg_text,
            extra: format!("op={name}"),
            dest_text,
        })
    }
}

/// 按**字符**下标切片（`CharStream` 的 pointer 是字符下标，不是字节下标）。
fn slice_from_char(s: &str, char_index: usize) -> String {
    s.char_indices()
        .nth(char_index)
        .map(|(byte, _)| s[byte..].to_string())
        .unwrap_or_default()
}

/// 取前 `char_count` 个字符的源文本（`CharStream.pointer` 的字符口径）。
fn head_chars(s: &str, char_count: usize) -> String {
    match s.char_indices().nth(char_count) {
        Some((byte, _)) => s[..byte].to_string(),
        None => s.to_string(),
    }
}

/// Kotlin `buildInstruction` 的类名映射（`code.name` → 语句类名）。
pub fn instruction_class(name: &str) -> &'static str {
    match name {
        "IF" | "SIF" => "IfStmt",
        "ELSEIF" => "ElseIfStmt",
        "ELSE" => "ElseStmt",
        "ENDIF" => "EndIfStmt",
        "SELECTCASE" => "SelectCaseStmt",
        "CASE" => "CaseStmt",
        "CASEELSE" => "CaseElseStmt",
        "ENDSELECT" => "EndSelectStmt",
        "FOR" | "REPEAT" => "ForStmt",
        "NEXT" | "REND" => "NextStmt",
        "WHILE" => "WhileStmt",
        "WEND" => "WendStmt",
        "DO" => "DoStmt",
        "LOOP" => "LoopStmt",
        "CATCH" => "CatchStmt",
        "ENDCATCH" => "EndCatchStmt",
        "DATALIST" | "ENDLIST" => "DataListStmt",
        "ENDDATA" | "ENDNOSKIP" | "ENDFUNC" => "EndBlockStmt",
        "DATA" | "DATAFORM" | "STRDATA" => "DataStmt",
        "PRINTDATA" | "PRINTDATAL" | "PRINTDATAW" | "PRINTDATAK" | "PRINTDATAKL"
        | "PRINTDATAKW" | "PRINTDATAD" | "PRINTDATADL" | "PRINTDATADW" => "PrintDataStmt",
        "JUMP" | "TRYJUMP" | "JUMPFORM" | "TRYJUMPFORM" | "TRYCJUMP" | "TRYCJUMPFORM"
        | "GOTO" | "TRYGOTO" | "GOTOFORM" | "TRYGOTOFORM" | "TRYCGOTO" | "TRYCGOTOFORM" => {
            "JumpStmt"
        }
        "CALL" | "TRYCALL" | "CALLFORM" | "TRYCALLFORM" | "TRYCCALL" | "TRYCCALLFORM"
        | "TRYCALLSTR" | "TRYCCALLSTR" => "CallStmt",
        "CALLF" | "TRYCALLF" | "CALLFORMF" | "TRYCALLFORMF" => "CallFStmt",
        "CALLSHARP" => "CallSharpStmt",
        "RETURN" => "ReturnStmt",
        "RETURNF" | "RETURNFORM" => "ReturnFStmt",
        "BREAK" | "CONTINUE" | "RESTART" | "QUIT" | "QUIT_AND_RESTART" | "FORCE_QUIT"
        | "FORCE_QUIT_AND_RESTART" | "STOPCALLTRAIN" => "FlowStmt",
        _ => "InstructionStmt",
    }
}

/// `LangKey.AbnormalPrint.render()` 的文本（PRINT 名后缀残留时）。
pub fn abnormal_print_text() -> &'static str {
    "PRINT异常"
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parser() -> StmtParser<'static> {
        let tables: &'static FunctionTables = Box::leak(Box::new(
            FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv"))
                .expect("funcodes.tsv 可解析"),
        ));
        StmtParser::new(tables).with_scoped_variables(false)
    }

    /// 语料实样（`衣服/PANTS.ERB:244`）：`++V:(F(ARG))` 带下标也是自增。
    /// 判据锚在 `Token::op` 的 text = 枚举名（`Increment`），不是字面 `"++"` ——
    /// `read_operator` 已把两个 `+` 吞成一个 token，比字面串会永远不等。
    #[test]
    fn increment_with_indices_is_assign_increment() {
        let rec = parser()
            .parse_code_line("++PANTS_COUNT:(加权随机角色内裤(ARG))", 1)
            .expect("自增行应可解析");
        assert_eq!(rec.class, "AssignStmt");
        assert_eq!(rec.code, "SET");
        assert_eq!(rec.extra, "op=INCREMENT");
        assert_eq!(rec.arg_text, "");
    }

    #[test]
    fn decrement_line_is_assign_decrement() {
        let rec = parser().parse_code_line("--FLAG:700", 1).expect("自减行应可解析");
        assert_eq!(rec.extra, "op=DECREMENT");
    }

    /// 未显式改开关的缺省解析器（= Kotlin `StmtParseConfig` 出厂值，VARI/VARS 可用）。
    fn default_parser() -> StmtParser<'static> {
        let tables: &'static FunctionTables = Box::leak(Box::new(
            FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv"))
                .expect("funcodes.tsv 可解析"),
        ));
        StmtParser::new(tables)
    }

    /// VARI / VARS 的开关缺省值必须 = Kotlin `StmtParseConfig.useScopedVariableInstruction`
    /// 的出厂值 `true`（`ParseSupport.kt:74`）：Kotlin 编译腿不传 stmtConfig
    /// （`CorpusCompile.kt:741`），eraFL 语料 1,450 处 VARI/VARS 全靠它；Rust 取 false 时
    /// 这些切片整片解析失败（实测 1,018 个切片），四件套不可能与 Kotlin 相等。
    #[test]
    fn scoped_variable_instruction_defaults_to_kotlin_true() {
        let rec = default_parser()
            .parse_code_line("VARI CSV_NO", 42)
            .expect("缺省开关下 VARI 应可解析");
        assert_eq!(rec.class, "VarDeclStmt");
        assert_eq!(rec.code, "VARI");
        assert_eq!(rec.arg_text, " CSV_NO", "VARI 实参 = 名之后全部字符");
        let rec = default_parser()
            .parse_code_line("VARS STR_GENRE", 266)
            .expect("缺省开关下 VARS 应可解析");
        assert_eq!(rec.code, "VARS");
        // 显式关掉（dump 探针口径）仍是拒绝。
        let err = parser()
            .parse_code_line("VARI CSV_NO", 42)
            .expect_err("关掉开关后 VARI 应报错");
        assert!(err.message.contains("UseScopedVariableInstruction"), "实际: {}", err.message);
    }

    /// eraFL `DEBUGMENU/MAPEDITER/MAPEDIT.ERB:73` 的最小用例：`DT_SELECT` 不是 FunctionCode、
    /// 也不是赋值，落在内建方法表（`funcodes.tsv` 的 `method DT_SELECT`）⇒ METHOD 腿。
    /// 这条腿走丢时整行落到赋值两段式，报「无法解释为赋值语句」。
    #[test]
    fn dt_select_head_parses_as_method() {
        let rec = default_parser()
            .parse_code_line("DT_SELECT \"GMAPDATA\",,, nodeDID", 73)
            .expect("DT_SELECT 应走 METHOD 腿");
        assert_eq!(rec.class, "MethodStmt");
        assert_eq!(rec.code, "METHOD");
        assert_eq!(rec.arg_text, "\"GMAPDATA\",,, nodeDID");
        assert_eq!(rec.extra, "label=DT_SELECT");
    }

    /// 诊断面：三条腿（命令 / 方法 / 赋值）全落空的行必须进 `--engine-report` 的
    /// `unknownCommands`。旧实现多挂了一条 `!head_allowed`，无档位（`active() == None` ⇒
    /// `head_allowed == true`）时这些行对报告完全隐形。
    #[test]
    fn uncovered_head_is_reported_even_when_head_allowed() {
        crate::engine_report::arm();
        let err = default_parser()
            .parse_code_line("FOOBAR_TAIL baz", 7)
            .expect_err("三条腿全落空应报解析失败");
        assert!(err.message.contains("无法解释为赋值语句"), "实际: {}", err.message);
        let rows = crate::engine_report::take_commands(&std::collections::HashMap::new());
        let hit = rows.iter().find(|r| r.name == "FOOBAR_TAIL");
        let hit = hit.unwrap_or_else(|| panic!("缺口行应进报告，实际 {rows:?}"));
        assert_eq!(hit.line, 8, "报告行号是 1 基（0 基 7 + 1）");
    }

    /// 裸 `+` 不是自增（原版 `行首为'+'但不是自增`）。
    #[test]
    fn lone_plus_is_not_increment() {
        let err = parser().parse_code_line("+1", 1).expect_err("裸 + 应报错");
        assert_eq!(err.message, "行首为'+'但不是自增");
    }
}

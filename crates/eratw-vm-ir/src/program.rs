//! `.erbc` 的**类型化模型**与构建器（CONTRACT-RUSTFULL §6.34 P2-4a）。
//!
//! 与 `rewrite` 的分工：`rewrite` 证明的是「字节 → 字节」的逐段编码规则（它逐字段读、逐字段写，
//! 但从不落地任何结构）。本模块把同一批规则落成**可被前端填充的模型**——`Program` 是
//! `ErbcWriter.encode(program)` 那一侧的内存形态，`CodeBuilder` 是 `CodeBuilder.kt` 的对应物
//! （追加序、去重、回填、函数表/标签表、调用点实参表、全局槽计数）。
//!
//! ## 已类型化的面（容器的全部 9 段）
//!
//! 段 0 串池 / 段 1 常量池 / 段 2 表达式池 / 段 3 语句池 / 段 4 函数表 / 段 5 指令流 /
//! 段 6 行表 / 段 7 调用点实参表 / 段 8 形参名表 —— `decode` 解成结构、`encode` 从结构重编码，
//! 容器里不再有「原字节直通」的段。
//!
//! 段 3（`StmtPool`）与段 2 共享同一套表达式节点布局，但**各持一张段内串池**、且语句记录
//! 按身份追加（`Program.addStatement:818`，严禁去重）。`TODO(P2-4d)`：前端把 `FunctionPass`
//! 的语句族填进模型（那一步才开始「自产」四件套）。
//!
//! ## 基线字段
//!
//! Kotlin 的 `CodeBuilder` 带六个基线（`codeBase` … `functionBase`，给补丁段拼接用）；本模块
//! 只做**单段**（全 0 基线），照原生编译一侧的实际用法收窄。放基线进来会把每个 pc/池下标
//! 都变成「绝对 vs 段内」两套算法，而 P2-4 的出口是「自产四件套 = 基线 sha」，用不到补丁段。
//! 需要时再加，不在本批预埋。

use crate::container;
use crate::java_unicode_upper::uppercase_str;
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};

/// 每条指令占 4 个 32 位字（`Instruction.kt:68`，ADR-004 定长）。
pub const WORDS: usize = 4;

/// 「无此操作数」哨兵（`SlotAddr.NONE` / `ErbcFormat.NONE_REF`，都是 `0xFFFFFFFF`）。
pub const NONE: i32 = -1;

/// `NONE` 的**无符号**形态（段 3 的节点/串下标用它表示「无此操作数」）。
pub const NONE_REF: u32 = u32::MAX;

/// 只在目标容量确实更大时 `reserve`（`Vec::reserve_additional` 语义，不做无用扩容）。
fn reserve_if_grown<T>(v: &mut Vec<T>, target: usize) {
    if target > v.capacity() {
        v.reserve(target - v.len());
    }
}

/// 调用点实参标志位（`ErbcFormat.CallArgFlags`：`:332` `IS_STR`、`:335` `PRESENT`、`:345` `IS_FLOAT`）。
pub const CALLARG_IS_STR: u8 = 0x01;
pub const CALLARG_PRESENT: u8 = 0x02;
pub const CALLARG_IS_FLOAT: u8 = 0x04;

/// 一条定长指令（`code[pc*4 .. pc*4+3]`）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Inst {
    pub op: i32,
    pub a: i32,
    pub b: i32,
    pub c: i32,
}

impl Inst {
    pub fn new(op: i32, a: i32, b: i32, c: i32) -> Self {
        Self { op, a, b, c }
    }
}

/// 段 29..=197 的语句指令（isa.yaml 169 条语句，见 `OpcodeTable.kt` 0..28 内部指令、
/// 29..197 语句段）：其 `a` 是**段 3 语句池**下标。其余内部指令（0..28 / 198+）的 `a`
/// 指向函数表 / 常量池 / 表达式池，不在本闸校验范围。
pub(crate) const STMT_OPCODE_MIN: i32 = 29;
pub(crate) const STMT_OPCODE_MAX: i32 = 197;

/// 代码 ↔ 段 3 语句池引用闸：每条语句指令的 `a` 必须落在语句池记录区间内；池为空却
/// 出现语句指令同样拒。失败返回点名（op / 引用下标 / 池长度）的错误，不裸下标访问。
///
/// 放在 `Program` 校验位（encode 装配与 decode 解包两条路径都过），而不是各消费点打补丁：
/// 任何把基线容器读进模型的消费方都在进比较器前被这道闸拦下，越界引用变成可读错误。
pub(crate) fn validate_stmt_refs(code: &[Inst], stmts: Option<&StmtPool>) -> Result<(), String> {
    let pool_len = stmts.map(|p| p.stmts.len()).unwrap_or(0);
    for (pc, inst) in code.iter().enumerate() {
        if !(STMT_OPCODE_MIN..=STMT_OPCODE_MAX).contains(&inst.op) {
            continue;
        }
        if pool_len == 0 {
            return Err(format!(
                "pc {pc} 语句指令 op={} 指向空语句池（段 3 未带记录）",
                inst.op
            ));
        }
        if inst.a < 0 || inst.a as usize >= pool_len {
            return Err(format!(
                "pc {pc} 语句指令 op={} 的语句池下标 a={} 越界（池共 {pool_len} 条）",
                inst.op, inst.a
            ));
        }
    }
    Ok(())
}

/// 段 7 调用点实参表的统一校验判据（`Program::decode`/`ProgramImage::call_args` 共用）：
/// pc 严格升序且落在指令流内、各站点实参非空、站点内 `position` 不重复。
pub(crate) fn validate_call_args_sites(
    call_args: &[CallSite<'_>],
    code_len: usize,
) -> Result<(), String> {
    let pc_until = code_len as i64;
    let mut prev_pc: Option<u32> = None;
    for site in call_args {
        if let Some(p) = prev_pc {
            if site.pc <= p {
                return Err(format!("调用点 pc 未严格升序（{} 之后是 {}）", p, site.pc));
            }
        }
        prev_pc = Some(site.pc);
        if site.pc as i64 >= pc_until {
            return Err(format!(
                "调用点 pc={} 越界（本段 pc 区间 [0, {pc_until}）",
                site.pc
            ));
        }
        if site.args.is_empty() {
            return Err(format!("调用点 pc={} 的实参表为空（v2 只登记非空表）", site.pc));
        }
        let mut positions: Vec<u32> = Vec::with_capacity(site.args.len());
        for a in &site.args {
            if positions.contains(&a.position) {
                return Err(format!("调用点 pc={} 的实参位重复: {}", site.pc, a.position));
            }
            positions.push(a.position);
        }
    }
    Ok(())
}

/// 函数表条目（`FunctionInfo` 的写侧字段；`ErbcWriter.writeFunctions:393-451`）。
///
/// `labels` 是**平行表**口径的合并形态（名字 + 绝对 pc，保持登记序）；容器里写成
/// `labelCount` + 逐条 `(nameIdx, pc)`。
///
/// PERF-05 借用化：名字类字段用 `Cow<'a, str>` —— `decode` 路径持 `Cow::Borrowed`
/// 切片（指向容器字节里段 4 内嵌串池的数据区，零堆分配），`CodeBuilder` 构建路径持
/// `Cow::Owned`。`Cow` 的借用态让 `emit_driver` 的 `sig_key` 能以零分配复制引用
/// （生命周期绑外部输入字节，不是绑 batch 自身 ⇒ 无自引用）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FuncInfo<'a> {
    pub name: Cow<'a, str>,
    pub entry_pc: i32,
    pub arity: i32,
    pub slot_count: i32,
    pub labels: Vec<(Cow<'a, str>, i32)>,
    pub param_names: Vec<Cow<'a, str>>,
}

/// 调用点的一个逐位实参（`ErbcWriter.writeCallArgs:520-529`）。
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct CallArg<'a> {
    pub position: u32,
    pub bucket: u32,
    pub is_str: bool,
    pub present: bool,
    pub is_float: bool,
    /// 裸 `VarRef` 实参的变量名；其余位为 `None`（容器里写 `NONE_REF`）。
    /// PERF-05：`decode` 路径 `Cow::Borrowed` 借自段 7 内嵌串池数据区。
    pub name: Option<Cow<'a, str>>,
}

impl<'a> CallArg<'a> {
    /// 由容器里的标志字节还原（未知位直接报错，不静默吞位）。
    pub fn from_flags(
        position: u32,
        bucket: u32,
        flags: u8,
        name: Option<Cow<'a, str>>,
    ) -> Result<Self, String> {
        if flags & !(CALLARG_IS_STR | CALLARG_PRESENT | CALLARG_IS_FLOAT) != 0 {
            return Err(format!("调用点实参标志位 0x{flags:02x} 含未定义位"));
        }
        Ok(Self {
            position,
            bucket,
            is_str: flags & CALLARG_IS_STR != 0,
            present: flags & CALLARG_PRESENT != 0,
            is_float: flags & CALLARG_IS_FLOAT != 0,
            name,
        })
    }

    pub fn flags(&self) -> u8 {
        let mut f = 0u8;
        if self.is_str {
            f |= CALLARG_IS_STR;
        }
        if self.present {
            f |= CALLARG_PRESENT;
        }
        if self.is_float {
            f |= CALLARG_IS_FLOAT;
        }
        f
    }
}

/// 一个调用点（`pc` 为**段内**指令下标；本模块单段，等于绝对 pc）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CallSite<'a> {
    pub pc: u32,
    pub args: Vec<CallArg<'a>>,
}

impl CallSite<'_> {
    /// borrowed → owned 深拷贝（`CodeBuilder` 内部保持 `'static`，借用侧要进构建器时用；
    /// 分配只发生在有名字的实参位上）。
    pub fn to_owned_deep(&self) -> CallSite<'static> {
        CallSite {
            pc: self.pc,
            args: self
                .args
                .iter()
                .map(|a| CallArg {
                    position: a.position,
                    bucket: a.bucket,
                    is_str: a.is_str,
                    present: a.present,
                    is_float: a.is_float,
                    name: a.name.as_ref().map(|n| Cow::Owned(n.as_ref().to_string())),
                })
                .collect(),
        }
    }
}

/// 格式串里的一段（`FormPart.Text` / `FormPart.Embedded`，`ErbcFormat.kt` FormPartTag）。
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum FormPart {
    /// 字面片段（`TEXT` 标签 + 串）
    Text(String),
    /// 嵌入表达式 + 转换（`EMBEDDED` 标签）
    Embedded { ast: u32, conv: FormConv },
}

/// 嵌入表达式的转换（`FormConversion` 三型，`ErbcWriter.writeNode:849-867`）。
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum FormConv {
    /// `%expr%`：宽度可缺省（`NONE_REF`）+ 左对齐位
    Curly { width: Option<u32>, align_left: bool },
    /// `{expr}`：同上
    Percent { width: Option<u32>, align_left: bool },
    /// `\@cond?真:假\@`：两个分支节点
    YenAt { if_true: u32, if_false: u32 },
}

/// 表达式节点（段 2 的一条记录；12 个标签见 `ErbcFormat` 的 `ExprTag`，
/// 写侧逐标签规则 `ErbcWriter.writeNode:745-874`，行/列恒在记录尾部 `pos():877-883`）。
///
/// 两类字段的存法是有意分开的：
/// - **节点间引用**（子表达式 / 形参宽度 / 格式转换分支）存**节点下标** `u32`；
/// - **字符串**存**值本身**，不存段内局部池下标。
///
/// 后者是关键：段的局部串池是**写侧现导出**的（`RecordSink.str` 在写节点时
/// `ErbcStringTable.intern`，`:653/:719/:758/:777/:791/:798/:806/:814/:820/:843`），
/// 存下标就等于把「池序」这份派生状态写进模型，前端一旦按不同序追加节点就会漂移；
/// 存值后「模型 → 字节」的池序由节点序唯一决定，与「字节 → 模型 → 字节」同口径。
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum ExprNode {
    IntLiteral { value: i64, line: i32, col: i32 },
    StrLiteral { value: String, line: i32, col: i32 },
    /// 8 字节 IEEE-754 raw bits（`writeNode:762-767`，与 `SpTimesArgument` 同法）
    FloatLiteral { bits: i64, line: i32, col: i32 },
    NullTerm { is_int: bool, line: i32, col: i32 },
    VarRef {
        name: String,
        /// 子键名（`strOpt`：缺省写 `NONE_REF`）
        sub_key: Option<String>,
        /// 操作数类型线值（`WireEnum.OPERAND_*`，写侧 `operandTypeWire:647-651`）
        operand_type: u8,
        /// 标志位 bit0（`isNoArg`）
        is_no_arg: bool,
        /// 标志位 bit1（`isConst`）
        is_const: bool,
        indices: Vec<u32>,
        line: i32,
        col: i32,
    },
    KeywordIndexArg {
        expr: u32,
        var_name: String,
        dim: i32,
        line: i32,
        col: i32,
    },
    FuncCall {
        name: String,
        operand_type: u8,
        /// 实参位（可含 `NONE_REF`）
        args: Vec<u32>,
        line: i32,
        col: i32,
    },
    Unary { op: String, operand: u32, line: i32, col: i32 },
    UnaryAfter { op: String, operand: u32, line: i32, col: i32 },
    Binary {
        op: String,
        left: u32,
        right: u32,
        operand_type: u8,
        line: i32,
        col: i32,
    },
    Ternary {
        cond: u32,
        if_true: u32,
        if_false: u32,
        operand_type: u8,
        line: i32,
        col: i32,
    },
    FormString { parts: Vec<FormPart>, line: i32, col: i32 },
}

impl ExprNode {
  /// 逐个引用的节点下标（校验与重编码都要按「子节点下标 < 本节点下标」判）。
    pub fn child_indices(&self) -> Vec<u32> {
        let mut out = Vec::new();
        let mut push = |v: u32| {
            if v != NONE as u32 {
                out.push(v);
            }
        };
        match self {
            ExprNode::VarRef { indices, .. } => indices.iter().copied().for_each(&mut push),
            ExprNode::KeywordIndexArg { expr, .. } => push(*expr),
            ExprNode::FuncCall { args, .. } => args.iter().copied().for_each(&mut push),
            ExprNode::Unary { operand, .. } | ExprNode::UnaryAfter { operand, .. } => push(*operand),
            ExprNode::Binary { left, right, .. } => {
                push(*left);
                push(*right);
            }
            ExprNode::Ternary {
                cond,
                if_true,
                if_false,
                ..
            } => {
                push(*cond);
                push(*if_true);
                push(*if_false);
            }
            ExprNode::FormString { parts, .. } => {
                for p in parts {
                    if let FormPart::Embedded { ast, conv } = p {
                        push(*ast);
                        match conv {
                            FormConv::Curly { width, .. } | FormConv::Percent { width, .. } => {
                                if let Some(w) = width {
                                    push(*w);
                                }
                            }
                            FormConv::YenAt { if_true, if_false } => {
                                push(*if_true);
                                push(*if_false);
                            }
                        }
                    }
                }
            }
            _ => {}
        }
        out
    }

    /// 逐个引用的节点下标**原地重写**（PERF-12 W1-1b 表达式池分片：局部下标 → 全局下标）。
    ///
    /// 与 [`Self::child_indices`] 同一套字段覆盖；`NONE`（缺省实参位、缺省格式宽度）不参与重写。
    pub fn remap_child_indices(&mut self, f: impl Fn(u32) -> u32) {
        let mut fix = |v: &mut u32| {
            if *v != NONE as u32 {
                *v = f(*v);
            }
        };
        match self {
            ExprNode::VarRef { indices, .. } => indices.iter_mut().for_each(&mut fix),
            ExprNode::KeywordIndexArg { expr, .. } => fix(expr),
            ExprNode::FuncCall { args, .. } => args.iter_mut().for_each(&mut fix),
            ExprNode::Unary { operand, .. } | ExprNode::UnaryAfter { operand, .. } => fix(operand),
            ExprNode::Binary { left, right, .. } => {
                fix(left);
                fix(right);
            }
            ExprNode::Ternary {
                cond,
                if_true,
                if_false,
                ..
            } => {
                fix(cond);
                fix(if_true);
                fix(if_false);
            }
            ExprNode::FormString { parts, .. } => {
                for p in parts {
                    if let FormPart::Embedded { ast, conv } = p {
                        fix(ast);
                        match conv {
                            FormConv::Curly { width, .. } | FormConv::Percent { width, .. } => {
                                if let Some(w) = width {
                                    fix(w);
                                }
                            }
                            FormConv::YenAt { if_true, if_false } => {
                                fix(if_true);
                                fix(if_false);
                            }
                        }
                    }
                }
            }
            _ => {}
        }
    }
}

/// 段 2 表达式池：段内局部串池（原样保留其序）+ 节点表（后序：子节点下标恒 < 父节点下标）
/// + 根表（每项是节点下标）。
///
/// **为什么连串池序都要存**：`ErbcWriter.writeExpressions:338-358` 的串池是「按节点序现导出」的
/// 派生量，但实测基线里**不是**首现序 —— `GREATER` 首次出现在第 3 个节点，却排在池的第 0 项
/// （增量编译的 `FunctionSlice` 重放会把基线段 2 的串池序带过来）。既然段内池序与节点序不必
/// 一一对应，模型就必须**照原样持有**这份池，否则「字节 → 模型 → 字节」会在段 2 头 20 字节处发散。
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct ExprPool {
    /// 段内局部串池（`STRING_TABLE` 口径；写侧按此序预置，节点里存字符串值）。
    pub strings: Vec<String>,
    pub nodes: Vec<ExprNode>,
    pub roots: Vec<u32>,
}

impl ExprPool {
    /// 结构校验：子节点与根都必须指到**已存在且更早**的节点（读侧零递归的前提）。
    pub fn validate(&self) -> Result<(), String> {
        for (i, node) in self.nodes.iter().enumerate() {
            for child in node.child_indices() {
                if child as usize >= i {
                    return Err(format!(
                        "表达式节点 {i} 引用了不小于自身下标的子节点 {child}（后序发射被破坏）"
                    ));
                }
            }
        }
        for (i, r) in self.roots.iter().enumerate() {
            if (*r as usize) >= self.nodes.len() {
                return Err(format!("表达式根 {i} 的节点下标 {r} 越界（共 {} 个节点）", self.nodes.len()));
            }
        }
        Ok(())
    }
}

/// 表达式节点构建器：**结构相等的子树共享一个节点**（`RecordSink.intern:632-640`）。
///
/// 与 Kotlin 的差别只在「相等」的比较对象：Kotlin 比 `Expr` 树，这里比**已经填好子下标的
/// 节点记录** —— 子下标记号本身就是规范化的（同一子树必然拿到同一下标），两种比较等价。
/// 一个节点在记录里**按写入序**出现的字符串（`writeNode` 的 `str()/strOpt()` 调用序）。
///
/// 段内串池的建表序必须与「写节点时 intern」逐位一致，否则节点里的下标就会指错项。
/// 归并期每个新节点都要走一遍；**零分配**（原实现建一个临时 `Vec<&str>`，全量 103 万个）。
fn for_each_node_string<'a, F: FnMut(&'a str)>(node: &'a ExprNode, mut f: F) {
    match node {
        ExprNode::StrLiteral { value, .. } => f(value.as_str()),
        ExprNode::VarRef { name, sub_key, .. } => {
            f(name.as_str());
            if let Some(k) = sub_key {
                f(k.as_str());
            }
        }
        ExprNode::KeywordIndexArg { var_name, .. } => f(var_name.as_str()),
        ExprNode::FuncCall { name, .. } => f(name.as_str()),
        ExprNode::Unary { op, .. } | ExprNode::UnaryAfter { op, .. } | ExprNode::Binary { op, .. } => {
            f(op.as_str())
        }
        ExprNode::FormString { parts, .. } => {
            for p in parts {
                if let FormPart::Text(t) = p {
                    f(t.as_str());
                }
            }
        }
        _ => {}
    }
}

/// 节点的结构哈希（`FxHash`，与 `Hash` 派生同字段序）。只定桶位、**不进产物**。
fn node_hash(node: &ExprNode) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = crate::fxhash::FxHasher::default();
    node.hash(&mut h);
    h.finish()
}

#[derive(Debug, Default, Clone)]
pub struct ExprArena {
    /// 结构去重表。PERF-TAIL-1：键从**整个节点**降成 `FxHash(节点)`，值为节点下标，
    /// 命中时与 `nodes[idx]` 逐字段比对确认。原实现把节点存了两份（`nodes` 一份 + 键一份，
    /// 后者是每次 miss 的深拷贝），全量 103 万个新节点 = 103 万次 `ExprNode::clone`
    /// （每个带 1–3 个 `String`）。
    memo: crate::fxhash::FxHashMap<u64, u32>,
    nodes: Vec<ExprNode>,
    strings: LocalPool,
}

impl ExprArena {
    /// 预置段内串池的一项（保持基线段 2 的池序；重复预置幂等）。
    pub fn seed_string(&mut self, s: &str) -> u32 {
        self.strings.intern(s)
    }

    /// 同 [`Self::seed_string`]，但**移动**入参：归并期 miss 路径零拷贝（PERF-TAIL-1）。
    pub fn seed_string_owned(&mut self, s: String) -> u32 {
        self.strings.intern_owned(s)
    }

    pub fn strings(&self) -> &[String] {
        &self.strings.items
    }

    /// 同 [`Self::intern`]，但**借用入参**（PERF-15）：命中即返回，miss 才克隆一次落池。
    ///
    /// 命中 memo 时**不碰串池**（Kotlin 的 `intern` 也是先查 memo 再 `writeNode`）——
    /// 结构相等的节点必然引用同一批字符串且顺序相同，重复 intern 只会是无害的空操作，
    /// 但跳过它才能与「池序 = 首次写入序」逐位一致。
    pub fn intern_ref(&mut self, node: &ExprNode) -> u32 {
        let h = node_hash(node);
        if let Some(&i) = self.memo.get(&h) {
            if self.nodes[i as usize] == *node {
                return i;
            }
            if let Some((j, _)) = self.nodes.iter().enumerate().find(|(_, n)| *n == node) {
                return j as u32;
            }
        }
        self.intern(node.clone())
    }

    /// 追加（或命中）一个节点的地址；**子节点必须已经 intern 过**（消费式，miss 路径零拷贝）。
    pub fn intern(&mut self, node: ExprNode) -> u32 {
        let h = node_hash(&node);
        if let Some(&i) = self.memo.get(&h) {
            if self.nodes[i as usize] == node {
                return i;
            }
            // 哈希碰撞兜底：线性确认同结构节点是否已在（正确性不依赖哈希质量）。
            if let Some((j, _)) = self.nodes.iter().enumerate().find(|(_, n)| **n == node) {
                return j as u32;
            }
        }
        // 节点自带的串按值入池（借用，不建中间 `Vec`：原实现每个 miss 都建一个 `Vec<&str>`）。
        for_each_node_string(&node, |s| {
            self.strings.intern(s);
        });
        let i = self.nodes.len() as u32;
        self.nodes.push(node);
        self.memo.insert(h, i);
        i
    }

    pub fn node_count(&self) -> usize {
        self.nodes.len()
    }

    pub fn nodes(&self) -> &[ExprNode] {
        &self.nodes
    }

    /// 把段内串池搬进 `StmtPool`（构建器收口用；段 2 侧直接搬 `strings` 字段）。
    fn strings_owned(&self) -> Vec<String> {
        self.strings.items.clone()
    }

    /// 把节点区搬进 `StmtPool`。
    fn nodes_owned(&self) -> Vec<ExprNode> {
        self.nodes.clone()
    }

    /// 消费式取走两张表（W1-1c 归并：节点**移动**进全局 arena，不再逐个 clone）。
    ///
    /// `commit` 的借用版必须 clone 每个节点（`ExprNode` 自带 `String`），全量语料上一次
    /// 归并要复制 290 万个节点；消费式直接 `move`，只在「结构相等而全局已有」的真命中
    /// 路径上丢弃，miss 路径零拷贝。
    pub fn into_parts(self) -> (Vec<String>, Vec<ExprNode>) {
        (self.strings.items, self.nodes)
    }

    /// 预留容量（归并期一次性预置，免去两百万级条目的多轮 rehash）。
    pub fn reserve(&mut self, strings: usize, nodes: usize) {
        if strings > self.strings.items.capacity() {
            self.strings.items.reserve(strings - self.strings.items.len());
            self.strings.index.reserve(strings);
        }
        if nodes > self.nodes.capacity() {
            self.nodes.reserve(nodes - self.nodes.len());
            self.memo.reserve(nodes);
        }
    }
}

/// 段 3 里一条 `CASE` 分支：`u8 kind | u32 left | u32 right | u32 op`（`ErbcWriter.writeCaseList:682-699`）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct CaseItem {
    pub kind: u8,
    pub left: u32,
    pub right: u32,
    pub op: u32,
}

/// 段 3 语句池里的一条语句（`ErbcWriter.writeStatement:1186-1275`）。
///
/// 记录头恒为 `u8 tag | i32 line | u32 raw | u32 code`，其后跟**类字段**，最后（除 34/35/36 外）
/// 跟一条参数记录。字段顺序一律照 Kotlin 写侧，`rewrite::encode_statement` 已用逐字节对拍钉过。
/// `tag` 取值见 `ErbcFormat.StmtTag:284-322`。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Stmt {
    pub tag: u8,
    pub line: i32,
    /// 语句在源文件里的绝对位置（`Statement.raw`）。
    pub raw: u32,
    /// 语句名在段内串池里的下标。
    pub code: u32,
    pub body: StmtBody,
    /// 参数记录；34 `FUNC_LABEL` / 35 `GOTO_LABEL` / 36 `SHARP` 的类字段自带 `ArgTag.NONE`，
    /// 此处为 `None`（`ErbcWriter.kt:1236-1272`）。
    pub arg: Option<Arg>,
}

impl Default for Stmt {
    fn default() -> Self {
        Stmt {
            tag: 0,
            line: 0,
            raw: 0,
            code: 0,
            body: StmtBody::NoFields,
            arg: None,
        }
    }
}

/// 语句的**类字段**（`StmtTag` 37 个标签，类字段只有 11 种形状）。
///
/// 同形状的标签共用一个变体（归属写在变体头上），模型不必为 23 个「无字段」标签各开一个空壳，
/// 又能保住每个字段的类型与顺序。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum StmtBody {
    /// 无类字段：1 `INSTRUCTION`、3 `PRINT_DATA`、8 `CALL_SHARP`、10 `VAR_DECL`、13 `ELSE`、
    /// 14 `END_IF`、17 `CASE_ELSE`、18 `END_SELECT`、19 `FOR`、20 `NEXT`、21 `REPEAT`、22 `REND`、
    /// 24 `WEND`、25 `DO`、27 `CATCH`、28 `END_CATCH`、29 `DATA_LIST`、30 `END_BLOCK`、31 `FLOW`。
    NoFields,
    /// 2 `PRINT`：`argType` 名 / `u16` 后缀位 / `i32` flag。
    Print { arg_type: u32, bits: u16, flag: i32 },
    /// 4 `ASSIGN`：目标槽 / 运算符名。
    Assign { dest: u32, op: u32 },
    /// 单个 u32：5 `JUMP`、6 `CALL`、7 `CALL_F`（标签/函数名）、9 `METHOD`（方法名）、
    /// 12 `ELSE_IF`（条件）、15 `SELECT_CASE`（目标）、23 `WHILE`（条件）、26 `LOOP`（条件，
    /// 可 `NONE_REF`）、33 `RETURN_F`（可 `NONE_REF`）、37 `DATA`（文本项）。
    One(u32),
    /// 11 `IF`：条件 + `u8 single`。
    If { cond: u32, single: u8 },
    /// 16 `CASE`：分支表。
    Case(Vec<CaseItem>),
    /// 32 `RETURN`：返回值列表（可含 `NONE_REF`）。
    Returns(Vec<u32>),
    /// 34 `FUNC_LABEL`：标签名 / 字符串表 / 自带 `ArgTag.NONE`。
    FuncLabel { name: u32, strings: Vec<u32>, none: u8 },
    /// 35 `GOTO_LABEL`：标签名 / 自带 `ArgTag.NONE`。
    GotoLabel { name: u32, none: u8 },
    /// 36 `SHARP`：关键字 / `i64` 值列 / 名 / `u8 isString` / 自带 `ArgTag.NONE`。
    Sharp { keyword: u32, values: Vec<i64>, name: u32, is_string: u8, none: u8 },
}

/// 一条参数记录（`ErbcWriter.writeArgument:889-1142`，`ArgTag` 47 个标签见 `ErbcFormat.kt:232-280`）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Arg {
    /// 标签只作**解码闸**：形状由 `body` 定，标签对不上就在读侧报错，不让形状推断悄悄吸收未知值。
    pub tag: u8,
    /// `constPreamble` 的 `header` bit0（`isConst`；置位必然伴随 bit1 载荷，`ErbcWriter.kt:709-717`）。
    pub is_const: bool,
    /// `header` bit1：跟着 `u32 constStr 下标 + i64 constInt`。
    pub konst: Option<(u32, i64)>,
    pub body: ArgBody,
}

impl Arg {
    /// `ArgTag.NONE`：无 preamble、无字段。
    pub fn none() -> Arg {
        Arg {
            tag: 0,
            is_const: false,
            konst: None,
            body: ArgBody::Void,
        }
    }
}

/// 参数的类字段。裸 u32 的有序组按**元数**归并（`U32xN`），归属写在变体头上；
/// 带列表/可选段的形状逐个命名。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ArgBody {
    /// 0 `NONE` 与 1 `VOID`：都没有字段。
    Void,
    /// 单 u32：2 `EXPRESSION`、9 `METHOD`、10 `PRINT_DATA`、12 `STR_DATA`、26 `SP_GET_INT`、
    /// 45 `SP_VARSIZE`（都是「项/表达式」下标）。
    One(u32),
    /// 3 `EXPRESSION_ARRAY`、33 `SP_PRINT_V`：`n×u32`。
    ExprList(Vec<u32>),
    /// 4 `EXPRESSIONS`：`n×(u8 类型 + u32 项)`。
    Types(Vec<(u8, u32)>),
    /// 5 `INT_ASIGN` / 6 `STR_ASIGN`：变量名 / `i32` 下标列 / 尾项（表达式或值）。
    VarArray { name: u32, array: Vec<i32>, tail: u32 },
    /// 7 `BIT`：目标槽 / 表达式列。
    Bit { dest: u32, exprs: Vec<u32> },
    /// 8 `CASE`。
    Cases(Vec<CaseItem>),
    /// 11 `REF`：引用名 / 源名 / 源项 / `u8 refByName`。
    Ref { ref_name: u32, src_name: u32, src_term: u32, by_name: u8 },
    /// 15 `SP_ARRAY_SORT`：目标 / `u8 sort` / 两个序号。
    ArraySort { dest: u32, sort: u8, a: u32, b: u32 },
    /// 19 `SP_CALL` / 20 `SP_CALLF` / 21 `SP_CALL_SHARP`：`callTriple`（名 / 实参列 / 形参列）。
    Call { name: u32, args: Vec<u32>, params: Vec<u32> },
    /// 24 `SP_DT_COLUMN_OPTIONS`：dt / column / `u8` 列位 / 表达式列。
    DtColumn { dt: u32, column: u32, cols: Vec<u8>, exprs: Vec<u32> },
    /// 31 `SP_PRINT_IMG`：名 / 名b / 名m / （`NONE_REF` ⇒ `None`，否则 `n×(u32 + u8)`）。
    PrintImg { name: u32, nameb: u32, namem: u32, parts: Option<Vec<(u32, u8)>> },
    /// 32 `SP_PRINT_SHAPE`：`n×(u32 + u8)`。
    Shape(Vec<(u32, u8)>),
    /// 35 `SP_SAVE_VAR`：项 / 消息串 / 字符串列。
    SaveVar { term: u32, sav_mes: u32, strings: Vec<u32> },
    /// 36 `SP_SET`：目标 / 项 / `u8 addConst`。
    Set { dest: u32, term: u32, add_const: u8 },
    /// 37 `SP_SET_ARRAY`：目标 / 表达式列 / （常量 `i64` 列，`NONE_REF` ⇒ `None`）/
    /// （串列，`NONE_REF` ⇒ `None`）。
    SetArray {
        dest: u32,
        exprs: Vec<u32>,
        ints: Option<Vec<i64>>,
        strs: Option<Vec<u32>>,
    },
    /// 38 `SP_SORTCHARA`：`u32(ref(sortKey)) + u8(sortOrder)`（内联在参数记录里，不走 `One`）。
    /// 写侧权威 `ErbcWriter.kt:1088-1090`；线值 0/1/2 = UNDEF/ASC/DESC（`ErbcFormat.kt:361-363`）。
    SortChara { key: u32, order: u8 },
    /// 43 `SP_TIMES` / 46 `STR_DOUBLE`：目标槽 + `f64`（按 `i64` 位模式存，与写侧 `f64` 同字节）。
    Times { dest: u32, value: i64 },
    /// 47 `HTML_PRINT_LINE_END`：项 / 行尾模式。
    HtmlLineEnd { term: u32, line_end: u32 },
    /// 两个裸 u32：17 `SP_BUTTON`、23 `SP_COPY_ARRAY`、27 `SP_HTML_PRINT`、34 `SP_SAVE_DATA`、
    /// 40 `SP_SWAP_CHARA`、41 `SP_SWAP_VAR`。
    U32x2([u32; 2]),
    /// 三个裸 u32：13 `SP_ARRAY_CONTROL`、16 `SP_BAR`、28 `SP_HTML_SPLIT`、29 `SP_INPUTS`、
    /// 30 `SP_POWER`。
    U32x3([u32; 3]),
    /// 四个裸 u32：22 `SP_COLOR`、25 `SP_FOR_NEXT`、39 `SP_SPLIT`、44 `SP_VAR_SET`。
    U32x4([u32; 4]),
    /// 五个裸 u32：14 `SP_ARRAY_SHIFT`（目标 + 4 个数）、18 `SP_CVAR_SET`（目标 + 4 个数）。
    U32x5([u32; 5]),
    /// 六个裸 u32：42 `SP_TINPUTS`。
    U32x6([u32; 6]),
}

/// 段 3 语句池：`u32 节点数 | u32 语句数 | 串池 | 表达式节点区 | 语句记录区`
/// （`ErbcWriter.writeStatements:360-391`）。
///
/// 与段 2 的两点差别：①这里有**第二张**串池 + 第二片节点区（段内局部，不与段 2 共享下标）；
/// ②语句记录**按身份追加、严禁去重**（`Program.addStatement:818`）—— 两条字段完全相同的语句
/// 也必须各占一条（行号/位置不同即不同语句，且 VM 的语句下标是对外语义的一部分）。
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct StmtPool {
    pub strings: Vec<String>,
    pub nodes: Vec<ExprNode>,
    pub stmts: Vec<Stmt>,
}

impl StmtPool {
    /// 结构校验：节点子引用必须更早、语句标签必须落在 1..=37、参数标签必须落在 0..=47。
    pub fn validate(&self) -> Result<(), String> {
        for (i, node) in self.nodes.iter().enumerate() {
            for child in node.child_indices() {
                if child as usize >= i {
                    return Err(format!(
                        "段 3 表达式节点 {i} 引用了不小于自身下标的子节点 {child}"
                    ));
                }
            }
        }
        for (i, s) in self.stmts.iter().enumerate() {
            if !(1..=37u8).contains(&s.tag) {
                return Err(format!("段 3 第 {i} 条语句的标签 {} 不在 1..=37", s.tag));
            }
            if let Some(a) = &s.arg {
                if a.tag > 47 {
                    return Err(format!("段 3 第 {i} 条语句的参数标签 {} 不在 0..=47", a.tag));
                }
            }
        }
        Ok(())
    }
}

/// `Program` 的 Rust 形态：`ErbcWriter.encode(program)` 的输入。
///
/// PERF-05 借用化：`'a` 绑定**解码输入的容器字节**。`decode` 路径下串池 / 函数表名 /
/// 调用点名全部持 `Cow::Borrowed` 切片（指向 402 MB 已读块内的段 0/4/7 数据区，
/// 零堆分配）；`CodeBuilder` 构建路径（前端 / 测试夹具）持 `Cow::Owned`，对任意
/// `'a` 都成立（返回 `Program<'static>` 即可自然协变到 `Program<'a>`）。
///
/// 池视图接口形状（PERF-12 前置，PLAN §8.9）：段 0 主池 / 段 4 / 段 7 的串一律经
/// `Cow<'a, str>` 访问，不与 `Vec<String>` 耦死 —— 未来把整块字节换成按分片读入
/// （`&'a [u8]` 每片独立），只需让各分片的串切片继续指到对应分片字节，`Program<'a>`
/// 与 `encode` 的接口形状不变。段 2/3 表达式/语句池保持 owned `String`（其节点值
/// 经 `ExprArena`/`CodeBuilder` 去重复用，借用化会牵动前端构建器，不在本批）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Program<'a> {
    pub version: u16,
    pub strings: Vec<Cow<'a, str>>,
    pub constants: Vec<i64>,
    /// 段 2 表达式池（`None` = 容器不带该段）。
    pub exprs: Option<ExprPool>,
    /// 段 3 语句池（`None` = 容器不带该段）。
    pub stmts: Option<StmtPool>,
    pub functions: Vec<FuncInfo<'a>>,
    pub entry_function: u32,
    pub global_slots: u32,
    pub code: Vec<Inst>,
    /// `None` = 容器不带行表（`FLAG_HAS_LINES` 为 0）。
    pub lines: Option<Vec<i32>>,
    pub call_args: Vec<CallSite<'a>>,
}

impl<'a> Program<'a> {
    pub fn instruction_count(&self) -> usize {
        self.code.len()
    }

    /// 从结构编码成容器字节（`ErbcWriter.Encoder.build` 的对应物）。
    ///
    /// PERF-15：**不喂哈希**。402 MB 的 sha256 实测 2.3 s，而摘要只在「与源容器比对」
    /// 这一个自检里用；`emit_native` 手上本来就有源容器字节，直接比字节比比摘要**更强**
    /// 也更便宜（memcmp 402 MB ≈ 40 ms）。要摘要的调用方走 [`Self::encode_digested`]。
    pub fn encode(&self) -> Result<Vec<u8>, String> {
        self.encode_impl()
    }

    /// 三条不变量（与 Kotlin 写侧一致）：函数表非空、入口在函数表内、`arity <= slotCount`；
    /// 另加本模块自己的：`entryPc`/标签 pc 落在本段 pc 区间、行表长度 == 指令条数、
    /// 调用点 pc 升序且各自实参非空。任一条破了都当场报错，绝不产出「自己读不回」的文件。
    ///
    fn encode_impl(&self) -> Result<Vec<u8>, String> {
        let section_count = match self.version {
            1 => 7usize,
            2 => 9usize,
            other => return Err(format!("不支持的容器版本 {other}（写侧只产出 v1/v2）")),
        };
        if self.code.is_empty() {
            return Err("空程序：指令流长度必须 > 0".to_string());
        }
        if self.functions.is_empty() {
            return Err("函数表为空".to_string());
        }
        if self.entry_function as usize >= self.functions.len() {
            return Err(format!(
                "入口函数下标越界: {}（函数表 {} 个）",
                self.entry_function,
                self.functions.len()
            ));
        }
        if let Some(lines) = &self.lines {
            if lines.len() != self.code.len() {
                return Err(format!(
                    "行号表长度({})与本段指令条数({})不符",
                    lines.len(),
                    self.code.len()
                ));
            }
        }
        if self.version < 2 && !self.call_args.is_empty() {
            return Err(format!(
                "v1 容器没有调用点实参段：程序带 {} 个调用点（段 7 是 v2 新增）",
                self.call_args.len()
            ));
        }
        if self.version < 2 && self.functions.iter().any(|f| !f.param_names.is_empty()) {
            return Err("v1 容器没有形参名段（段 8 是 v2 新增）".to_string());
        }
        self.validate_functions()?;
        self.validate_call_args()?;
        validate_stmt_refs(&self.code, self.stmts.as_ref())?;
        // 分段计时（`ERBCC_TIMING=1`）：装配段 402 MB 里哪一段贵，不量就只能猜。
        let mut tm = crate::timing::Timing::from_env("encode");
        tm.lap("validate");

        let mut bodies: Vec<Option<Vec<u8>>> = vec![None; section_count];
        bodies[container::SECTION_STRINGS] = encode_string_pool(&self.strings);
        tm.lap("sec-strings");
        bodies[container::SECTION_CONSTANTS] = encode_constants(&self.constants);
        tm.lap("sec-constants");
        bodies[container::SECTION_EXPRESSIONS] = match &self.exprs {
            Some(pool) => {
                pool.validate()?;
                if pool.roots.is_empty() {
                    None
                } else {
                    Some(encode_expr_pool(pool)?)
                }
            }
            None => None,
        };
        tm.lap("sec-exprs");
        bodies[container::SECTION_STATEMENTS] = match &self.stmts {
            Some(pool) => {
                pool.validate()?;
                tm.lap("stmt-validate");
                if pool.stmts.is_empty() {
                    None
                } else {
                    Some(encode_stmt_pool(pool)?)
                }
            }
            None => None,
        };
        tm.lap("sec-stmts");
        bodies[container::SECTION_FUNCTIONS] = Some(encode_functions(self)?);
        tm.lap("sec-functions");
        bodies[container::SECTION_CODE] = Some(encode_code(&self.code));
        tm.lap("sec-code");
        bodies[container::SECTION_LINES] =
            self.lines.as_ref().map(|lines| encode_lines(lines));
        tm.lap("sec-lines");
        if section_count > container::SECTION_CALL_ARGS {
            bodies[container::SECTION_CALL_ARGS] = encode_call_args(&self.call_args);
        }
        if section_count > container::SECTION_PARAM_NAMES {
            bodies[container::SECTION_PARAM_NAMES] = encode_param_names(&self.functions);
        }
        tm.lap("sec-callargs+params");

        let mut flags: u16 = 0;
        if bodies[container::SECTION_LINES].is_some() {
            flags |= 0x0001;
        }
        if bodies[container::SECTION_EXPRESSIONS].is_some() {
            flags |= 0x0002;
        }
        if bodies[container::SECTION_STATEMENTS].is_some() {
            flags |= 0x0004;
        }
        if section_count > container::SECTION_CALL_ARGS && bodies[container::SECTION_CALL_ARGS].is_some() {
            flags |= 0x0008;
        }
        if section_count > container::SECTION_PARAM_NAMES && bodies[container::SECTION_PARAM_NAMES].is_some() {
            flags |= 0x0010;
        }

        let mut offsets = vec![0u32; section_count];
        let mut cursor = container::first_section_offset(section_count);
        for (i, body) in bodies.iter().enumerate() {
            if let Some(b) = body {
                offsets[i] = cursor as u32;
                cursor += b.len();
            }
        }
        let mut header = Vec::with_capacity(container::first_section_offset(section_count));
        header.extend_from_slice(&container::MAGIC);
        header.extend_from_slice(&self.version.to_le_bytes());
        header.extend_from_slice(&flags.to_le_bytes());
        header.extend_from_slice(&(section_count as u16).to_le_bytes());
        for off in &offsets {
            header.extend_from_slice(&off.to_le_bytes());
        }
        // 一次要到总长：段正文合计 402 MB，逐段 extend 的增长期会多次 realloc + 整段拷贝。
        let mut out = header;
        out.reserve(cursor - out.len());
        for body in bodies.iter().flatten() {
            out.extend_from_slice(body);
        }
        tm.lap("copy");
        if out.len() != cursor {
            return Err(format!(
                "容器总长({})与段表推算的结束偏移({cursor})不符：段正文与段表不一致",
                out.len()
            ));
        }
        tm.report();
        Ok(out)
    }

    fn validate_functions(&self) -> Result<(), String> {
        let pc_until = self.code.len() as i32;
        // PERF-05：借用化后名字切片散布在容器大块里，线性 `contains` 的 O(n²) 比较
        // （12 万函数 × 平均 6 万次）会放大成纯 cache-miss 开销 —— 换 HashSet，
        // 重复判定口径不变（同名多条函数表条目仍当场报错）。
        let mut seen: HashSet<&str> = HashSet::with_capacity(self.functions.len());
        for f in &self.functions {
            if !seen.insert(f.name.as_ref()) {
                return Err(format!("函数重复声明: {}", f.name));
            }
            if f.entry_pc < 0 || f.entry_pc >= pc_until {
                return Err(format!(
                    "函数 {} 的 entryPc={} 越界（本段 pc 区间 [0, {pc_until}）",
                    f.name, f.entry_pc
                ));
            }
            if f.arity < 0 || f.slot_count < 0 {
                return Err(format!(
                    "函数 {} 的 arity/slotCount 为负: {}/{}",
                    f.name, f.arity, f.slot_count
                ));
            }
            if f.arity > f.slot_count {
                return Err(format!(
                    "函数 {} 的 arity({}) 大于 slotCount({})：实参复制会越出被调帧槽区间",
                    f.name, f.arity, f.slot_count
                ));
            }
            for (name, pc) in &f.labels {
                if *pc < 0 || *pc >= pc_until {
                    return Err(format!(
                        "函数 {} 的标签 ${name} 的 pc={pc} 越界（本段 pc 区间 [0, {pc_until}）",
                        f.name
                    ));
                }
            }
        }
        Ok(())
    }

    fn validate_call_args(&self) -> Result<(), String> {
        validate_call_args_sites(&self.call_args, self.code.len())
    }
}

/// 从容器字节解成结构（`ErbcReader`/`ProgramLoader` 的编译期对应面）。
/// PERF-05：返回 `Program<'a>` —— 段 0 串池 / 段 4 函数表名 / 段 7 调用点名全部持
/// `Cow::Borrowed` 切片，指向输入字节内的数据区，解码期对这三类名字**零堆分配**
/// （常量池本来就是 `i64` 值，无分配）。`'a` 绑定 `bytes` 的借用 ⇒ 借用化的名字天然
/// 活不过输入块，`emit_native` 里 `sig_key` 据此借到 batch 结束而无自引用。
///
/// 池视图替换面（PERF-12 前置）：`read_string_table` 只要求 `Cur<'a>` 给出 `&'a [u8]`
/// 数据区 —— 将来容器字节换成「按分片读入」，各段的 `&'a str` 切片改指对应分片即可，
/// 本函数签名与 `Program<'a>`/`encode` 的接口形状不变。
pub fn decode<'a>(bytes: &'a [u8]) -> Result<Program<'a>, String> {
    let header = container::parse(bytes).map_err(|e| container::message_of(&e))?;
    let section_count = header.section_count as usize;
    let body = |section: usize| -> Result<Option<&'a [u8]>, String> {
        if !header.is_present(section) {
            return Ok(None);
        }
        let (from, to) = header
            .section_range(section, bytes.len())
            .map_err(|e| container::message_of(&e))?;
        Ok(Some(&bytes[from..to]))
    };

    let strings: Vec<Cow<'a, str>> = match body(container::SECTION_STRINGS)? {
        Some(b) => read_string_pool(b)?
            .into_iter()
            .map(Cow::Borrowed)
            .collect(),
        None => Vec::new(),
    };
    let constants = match body(container::SECTION_CONSTANTS)? {
        Some(b) => read_constants(b)?,
        None => Vec::new(),
    };
    let exprs = match body(container::SECTION_EXPRESSIONS)? {
        Some(b) => Some(read_expr_pool(b)?),
        None => None,
    };
    let stmts = match body(container::SECTION_STATEMENTS)? {
        Some(b) => Some(read_stmt_pool(b)?),
        None => None,
    };

    let func_body = body(container::SECTION_FUNCTIONS)?
        .ok_or("容器缺段 4（函数表）：v1/v2 都必需")?;
    let (mut functions, entry_function, global_slots) = read_functions(func_body)?;

    let code_body = body(container::SECTION_CODE)?.ok_or("容器缺段 5（指令流）")?;
    let code = read_code(code_body)?;

    let lines = match body(container::SECTION_LINES)? {
        Some(b) => Some(read_lines(b)?),
        None => None,
    };

    let call_args = match body(container::SECTION_CALL_ARGS)? {
        Some(b) => read_call_args(b)?,
        None => Vec::new(),
    };

    if let Some(b) = body(container::SECTION_PARAM_NAMES)? {
        let names = read_param_names(b)?;
        if names.len() != functions.len() {
            return Err(format!(
                "段 8 函数条数({})与段 4 函数表({})不符",
                names.len(),
                functions.len()
            ));
        }
        for (f, n) in functions.iter_mut().zip(names) {
            f.param_names = n;
        }
    }

    if section_count > 9 {
        return Err(format!("段数 {section_count} 超出 v1/v2 的 7/9"));
    }

    let program = Program {
        version: header.version,
        strings,
        constants,
        exprs,
        stmts,
        functions,
        entry_function,
        global_slots,
        code,
        lines,
        call_args,
    };
    // 解码即校验：解出来的结构必须能原样写回（否则「读得进、写不回」本身就是缺陷）。
    program.validate_functions()?;
    program.validate_call_args()?;
    validate_stmt_refs(&program.code, program.stmts.as_ref())?;
    Ok(program)
}

/// 把解出来的模型**重放进构建器**再收尾成新 `Program`（`CodeBuilder` 语义的活体验证）。
///
/// 用途：`decode` 只证明「读得进、写得出」；本函数额外要求构建器本身能承接一份**真实**
/// 程序（119,288 个函数 / 5,116,694 条指令 / 每个函数内 `$标签` / 156,759 个调用点）并
/// 产出同样的结构 —— 即 `emit`/`patch` 之外的 `declareFunction`/`declareLabel`/
/// `declareCallArgs`/池追加序/去重全部与 Kotlin 同口径。
///
/// 池按**解码序**（= 原容器里的下标序 = 首次出现序）重放：去重只做命中，不改变下标。
/// `global_slots` 不是构建器可累积的量（容器里是计数、不是槽号集合），故收尾后原值覆盖。
pub fn replay(program: &Program<'_>) -> Result<Program<'static>, String> {
    let mut b = CodeBuilder::new();
    for s in &program.strings {
        b.string(s);
    }
    for c in &program.constants {
        b.constant(*c);
    }
    for (i, inst) in program.code.iter().enumerate() {
        let line = program.lines.as_ref().map(|l| l[i]).unwrap_or(-1);
        b.emit(inst.op, inst.a, inst.b, inst.c, line);
    }
    for (i, f) in program.functions.iter().enumerate() {
        let param_names: Vec<String> = f
            .param_names
            .iter()
            .map(|n| n.as_ref().to_string())
            .collect();
        b.declare_function(&f.name, f.entry_pc, f.arity, f.slot_count, param_names)?;
        for (name, pc) in &f.labels {
            b.declare_label(i as u32, name, *pc)?;
        }
    }
    if let Some(pool) = &program.exprs {
        for s in &pool.strings {
            b.seed_expr_string(s);
        }
    }
    for node in program.exprs.as_ref().map(|p| p.nodes.as_slice()).unwrap_or(&[]) {
        b.intern_expr(node.clone());
    }
    if let Some(pool) = &program.exprs {
        for (i, root) in pool.roots.iter().enumerate() {
            let got = b.expr_root(*root);
            if got as usize != i {
                return Err(format!(
                    "表达式根 {i} 重放后落到 {got}：根表结构与节点池不自洽（有重复根）"
                ));
            }
        }
    }
    for site in &program.call_args {
        b.declare_call_args(site.pc, site.to_owned_deep().args);
    }
    let mut out = b.build(program.entry_function)?;
    out.global_slots = program.global_slots;
    out.stmts = program.stmts.clone();
    Ok(out)
}

/// `CodeBuilder.kt:2533-2891` 的对应物：单段构建器。
#[derive(Debug, Default, Clone)]
pub struct CodeBuilder {
    code: Vec<Inst>,
    lines: Vec<i32>,
    strings: Vec<String>,
    /// PERF-13（2026-12-09）：全局四池的去重索引换 FxHash（段 0 串池 2.1 M 项、
    /// 常量 / 根 / 调用点同量级；SipHash 在这些短键上是纯开销）。哈希只定桶位，
    /// 池序由按身份追加的 `Vec` 决定 ⇒ 产物字节不受影响。
    string_index: crate::fxhash::FxHashMap<String, u32>,
    constants: Vec<i64>,
    constant_index: crate::fxhash::FxHashMap<i64, u32>,
    /// 构建器内部保持 owned（`'static`）：`build` 产出的模型名字全持 `Cow::Owned`，
    /// 对任意 `'a` 协变成立；借用侧（`decode` 产物）要进构建器时在入口处深拷贝。
    /// 这样 `CodeBuilder` 不带生命周期参数，前端（family.rs）签名零波及。
    functions: Vec<FuncInfo<'static>>,
    name_to_index: crate::fxhash::FxHashMap<String, usize>,
    call_args: Vec<CallSite<'static>>,
    /// `pc → call_args` 下标（PERF-06）：同 pc 覆盖语义不变，免去 15 万调用点的线性
    /// `find`（全量语料上是 O(n²)，实测占装配「build」相位的大头）。
    call_site_index: crate::fxhash::FxHashMap<u32, usize>,
    global_slots: i32,
    /// 表达式节点 arena（结构相等即共享，`ExprArena`）。
    expr_arena: ExprArena,
    /// 表达式根表（每项是节点下标）；`expr_root_index` 负责「结构相等复用同一条目」。
    expr_roots: Vec<u32>,
    expr_root_index: crate::fxhash::FxHashMap<u32, u32>,
    /// 段 3 的**另一片**节点 arena 与串池（段内局部，不与段 2 共享下标）。
    stmt_arena: ExprArena,
    /// 段 3 语句池：**按身份追加**，不做任何去重（`Program.addStatement:818`）。
    stmts: Vec<Stmt>,
}

impl CodeBuilder {
    pub fn new() -> Self {
        Self::default()
    }

    /// 预分配构造器（PERF-06 两遍法）：装配方在开工前已能从源模型数出 code / 函数表 /
    /// 调用点的精确条数，一次 `with_capacity` 到位，免去 5.4M 条指令增长期的多次 realloc。
    /// 标签挂在各 `FuncInfo` 内部，容量不在此预置（每函数标签极少，分配可忽略）。
    pub fn with_capacity(code_count: usize, function_count: usize, call_site_count: usize) -> Self {
        CodeBuilder {
            code: Vec::with_capacity(code_count),
            lines: Vec::with_capacity(code_count),
            functions: Vec::with_capacity(function_count),
            call_args: Vec::with_capacity(call_site_count),
            call_site_index: crate::fxhash::fx_map_with_capacity(call_site_count),
            ..Default::default()
        }
    }

    /// 归并期容量预置（W1-1c：每 unit 的局部池同时驻留，全局池一次长到终态）。
    ///
    /// 全量语料上段 0 串 1.8 万、段 3 串 213 万、段 3 节点 100 万、段 2 节点 190 万、
    /// 语句 205 万条 —— 不预置就要为每个池经历约 20 轮扩容 + 全量 rehash
    /// （`ir.rs:1619` 的 `PoolIndex::with_capacity` 记的是同一个坑）。
    pub fn reserve_for_merge(
        &mut self,
        strings: usize,
        constants: usize,
        stmt_strings: usize,
        stmt_nodes: usize,
        stmts: usize,
        expr_strings: usize,
        expr_nodes: usize,
        expr_roots: usize,
    ) {
        reserve_if_grown(&mut self.strings, strings);
        self.string_index
            .reserve(strings.saturating_sub(self.string_index.len()));
        reserve_if_grown(&mut self.constants, constants);
        self.constant_index
            .reserve(constants.saturating_sub(self.constant_index.len()));
        reserve_if_grown(&mut self.stmts, stmts);
        reserve_if_grown(&mut self.expr_roots, expr_roots);
        self.expr_root_index
            .reserve(expr_roots.saturating_sub(self.expr_root_index.len()));
        self.stmt_arena.reserve(stmt_strings, stmt_nodes);
        self.expr_arena.reserve(expr_strings, expr_nodes);
    }

    /// 只预置段 2 表达式池（`absorb_expr_pools` 前的独立 builder 用）。
    pub fn reserve_expr_pools(&mut self, strings: usize, nodes: usize, roots: usize) {
        reserve_if_grown(&mut self.expr_roots, roots);
        self.expr_root_index
            .reserve(roots.saturating_sub(self.expr_root_index.len()));
        self.expr_arena.reserve(strings, nodes);
    }

    /// 整体搬运另一份 builder 的**段 2 表达式池**（串 / 节点区 / 根表 / 根索引）。
    ///
    /// 成立前提：目标 builder 的段 2 池**必须为空**（`CodeBuilder::new()` 之后从未写过）。
    /// 段 2 的三张表不与段 0/1/3 共享任何下标，故「在自己的 builder 里按装载序单独归并、
    /// 最后整体搬回」与「在主 builder 里逐 unit 归并」逐字节等价 —— 这是把段 2 归并
    /// 挪到独立线程的唯一根据（`rustcompile.rs` 阶段 C 的两路并行）。
    pub fn absorb_expr_pools(&mut self, other: CodeBuilder) {
        debug_assert_eq!(self.expr_arena.node_count(), 0, "目标段 2 节点区必须为空");
        debug_assert_eq!(self.expr_roots.len(), 0, "目标段 2 根表必须为空");
        self.expr_arena = other.expr_arena;
        self.expr_roots = other.expr_roots;
        self.expr_root_index = other.expr_root_index;
    }

    /// 指令流的可写切片（归并期延后平移用：先按装载序搬入，再统一切片重定位）。
    pub fn code_range_mut(&mut self, from: usize, len: usize) -> &mut [Inst] {
        &mut self.code[from..from + len]
    }

    /// 下一条要发射的指令下标（`CodeBuilder.kt:2570` `here()`）。
    pub fn here(&self) -> i32 {
        self.code.len() as i32
    }

    /// 发射一条指令，返回其 pc（`CodeBuilder.kt:2576`）。
    pub fn emit(&mut self, op: i32, a: i32, b: i32, c: i32, line: i32) -> i32 {
        let pc = self.here();
        self.code.push(Inst::new(op, a, b, c));
        self.lines.push(line);
        pc
    }

    /// 一次搬进一段**已定型**的指令流 + 行表（W1-1c 发射并行的归并入口）。
    ///
    /// 等价于对 `code` 逐条 [`Self::emit`]，但省掉 540 万次逐条 push（`Vec::append` 走
    /// 一次预留 + memcpy）。调用方保证两表等长且池槽**已是全局下标**。
    pub fn append_code(&mut self, mut code: Vec<Inst>, mut lines: Vec<i32>) {
        debug_assert_eq!(code.len(), lines.len(), "指令流与行表必须等长");
        self.code.append(&mut code);
        self.lines.append(&mut lines);
    }

    /// 回填操作数（`operand ∈ 1..=3`，`CodeBuilder.kt:2594`）。
    pub fn patch(&mut self, pc: i32, operand: usize, value: i32) -> Result<(), String> {
        if !(1..=3).contains(&operand) {
            return Err(format!("operand 必须是 1..=3: {operand}"));
        }
        let idx = usize::try_from(pc).map_err(|_| format!("pc 越界: {pc}"))?;
        let total = self.code.len();
        let inst = self
            .code
            .get_mut(idx)
            .ok_or_else(|| format!("pc 越界: {pc}（本段已发射 {total} 条）"))?;
        match operand {
            1 => inst.a = value,
            2 => inst.b = value,
            _ => inst.c = value,
        }
        Ok(())
    }

    /// 追加常量（按值去重，`ConstantPool.addLong:682`），返回池下标。
    pub fn constant(&mut self, value: i64) -> u32 {
        if let Some(i) = self.constant_index.get(&value) {
            return *i;
        }
        let i = self.constants.len() as u32;
        self.constants.push(value);
        self.constant_index.insert(value, i);
        i
    }

    /// 追加字符串（按值去重，`ConstantPool.addString:692`），返回池下标。
    pub fn string(&mut self, value: &str) -> u32 {
        if let Some(i) = self.string_index.get(value) {
            return *i;
        }
        let i = self.strings.len() as u32;
        self.strings.push(value.to_string());
        self.string_index.insert(value.to_string(), i);
        i
    }

    /// 同 [`Self::string`]，但**移动**入参：段 0 归并期少一次堆分配（PERF-TAIL-1）。
    pub fn string_owned(&mut self, value: String) -> u32 {
        if let Some(i) = self.string_index.get(value.as_str()) {
            return *i;
        }
        let i = self.strings.len() as u32;
        self.string_index.insert(value.clone(), i);
        self.strings.push(value);
        i
    }

    /// 预置段内串池的一项（保持基线段 2 的池序；重复预置幂等）。
    pub fn seed_expr_string(&mut self, s: &str) -> u32 {
        self.expr_arena.seed_string(s)
    }

    /// 追加（或命中）一个表达式节点，返回节点下标（`RecordSink.intern:632-640`）。
    pub fn intern_expr(&mut self, node: ExprNode) -> u32 {
        self.expr_arena.intern(node)
    }

    /// [`Self::intern_expr`] 的借用入参版（PERF-15）：命中 memo 时**不克隆节点**。
    ///
    /// 全量装配要从源池按序重登记 1,028,717 个节点，而它们在源池里已经去重过 ⇒
    /// 逐个 `clone()` 进去必然是命中；旧写法为此深拷贝了 100 万个 `ExprNode`
    /// （每个带 1–3 个 `String`），实测 1.0 s。只有真 miss（新节点）才克隆一次。
    pub fn intern_expr_ref(&mut self, node: &ExprNode) -> u32 {
        self.expr_arena.intern_ref(node)
    }

    /// 把已有节点登记为表达式池的一条根，返回**根序号**（= `_EVAL_INT/_EVAL_STR` 的 a）。
    ///
    /// 去重口径照 `ConstantPool.addExpr:701-712`「结构相等即复用同一条目」：子下标记号已规范化，
    /// 于是「同一个节点下标当根」与「结构相等的两棵树」是同一件事 ⇒ 按节点下标去重。
    pub fn expr_root(&mut self, node: u32) -> u32 {
        if let Some(i) = self.expr_root_index.get(&node) {
            return *i;
        }
        let i = self.expr_roots.len() as u32;
        self.expr_roots.push(node);
        self.expr_root_index.insert(node, i);
        i
    }

    /// 已登记表达式根条数（= 段 2 的 `rootCount` / 表达式池绝对条数）。
    pub fn expr_count(&self) -> usize {
        self.expr_roots.len()
    }

    /// 段 2 全局表达式节点条数（W1-1b 分片读数：引入/命中）。
    pub fn expr_node_count(&self) -> usize {
        self.expr_arena.node_count()
    }

    /// 段 2 池快照 `(串表, 节点表, 根表)`（W1-1b 单测：分片归并 vs 直写全局逐项对拍）。
    pub fn expr_snapshot(&self) -> (Vec<String>, Vec<ExprNode>, Vec<u32>) {
        (
            self.expr_arena.strings().to_vec(),
            self.expr_arena.nodes().to_vec(),
            self.expr_roots.clone(),
        )
    }

    /// 段 0 全局串池条数（R9-D D3 只读访问器；构建器只追加，快照供闸逐位硬比）。
    pub fn string_count(&self) -> usize {
        self.strings.len()
    }

    /// 段 1 全局常量池条数（R9-D D3）。
    pub fn constant_count(&self) -> usize {
        self.constants.len()
    }

    /// 取走段 2 表达式 arena 与根表（PERF-12 W1-1b 表达式池分片）。
    ///
    /// `allocate_unit_pools` 在 unit 收尾时把全局二者**换出**、换成空的一份，于是该 unit 的
    /// `seed_expr_string` / `intern_expr` / `expr_root` 全部落在 unit 局部 arena 上（局部下标）；
    /// 收尾再取回局部内容、把全局二者**换回**。归并期由
    /// [`crate::shard_relocation::LocalExprPool::commit`] 按装载序重放进全局池。
    pub fn swap_expr_arena(&mut self, incoming: ExprArena) -> ExprArena {
        std::mem::replace(&mut self.expr_arena, incoming)
    }

    /// 取走表达式根表（`(roots, roots_index)`），与 [`Self::swap_expr_arena`] 配套。
    pub fn swap_expr_roots(
        &mut self,
        incoming: (Vec<u32>, crate::fxhash::FxHashMap<u32, u32>),
    ) -> (Vec<u32>, crate::fxhash::FxHashMap<u32, u32>) {
        let old = (
            std::mem::replace(&mut self.expr_roots, incoming.0),
            std::mem::replace(&mut self.expr_root_index, incoming.1),
        );
        old
    }

    /// 取走**段 3** 的 arena（段内串池 + 节点区），换成空的一份（W1-1c 段 3 分片）。
    ///
    /// 段 3 的两张表都装在这**同一片** `ExprArena` 里（`stmt_arena.strings` / `.nodes`），
    /// 与段 2 的 `expr_arena` 结构相同但不共享下标，故可照搬 [`Self::swap_expr_arena`]
    /// 的做法：unit 发射前换出、收尾换回，`seed_stmt_string` / `intern_stmt_node` 全部
    /// 落在 unit 局部 arena 上（局部下标）。归并期由
    /// [`crate::shard_relocation::LocalStmtArena::commit`] 按装载序重放，再由
    /// [`crate::shard_relocation::relink_stmt_slots`] 把语句记录里的局部下标翻成全局。
    pub fn swap_stmt_arena(&mut self, incoming: ExprArena) -> ExprArena {
        std::mem::replace(&mut self.stmt_arena, incoming)
    }

    /// 段 0 串池快照（按首次插入序，去重后）。
    pub fn strings_snapshot(&self) -> Vec<String> {
        self.strings.clone()
    }

    /// 段 1 常量池快照（按首次插入序，去重后）。
    pub fn constants_snapshot(&self) -> Vec<i64> {
        self.constants.clone()
    }

    /// 段 7 调用点实参表条数（R9-D D4）。
    pub fn call_args_count(&self) -> usize {
        self.call_args.len()
    }

    /// 段 7 调用点表只读切片（pc 升序由 `build` 收口；登记序在 build 前可能未排序）。
    pub fn call_args_snapshot(&self) -> &[CallSite<'static>] {
        &self.call_args
    }

    /// 取走段 7 调用点表（W1-1c 发射并行的归并入口：unit 私有 builder 里那份是本 unit 的）。
    pub fn into_call_args(self) -> Vec<CallSite<'static>> {
        self.call_args
    }

    /// 段 4 头全局槽数（R9-D D6 只读；基线为 0）。
    pub fn global_slot_count(&self) -> i32 {
        self.global_slots
    }

    /// 预置段 3 串池的一项（保持基线段 3 的池序；重复预置幂等）。
    pub fn seed_stmt_string(&mut self, s: &str) -> u32 {
        self.stmt_arena.seed_string(s)
    }

    /// 预置段 3 串池的一项，**移动**入参（归并期消费式重放用）。
    pub fn seed_stmt_string_owned(&mut self, s: String) -> u32 {
        self.stmt_arena.seed_string_owned(s)
    }

    /// 追加（或命中）段 3 的一个表达式节点（段内局部 arena，结构与段 2 相同）。
    pub fn intern_stmt_node(&mut self, node: ExprNode) -> u32 {
        self.stmt_arena.intern(node)
    }

    /// 追加一条语句记录，返回语句下标（`Program.addStatement:818`）。
    ///
    /// **绝不按结构去重**：语句池是「编译顺序」的载体，语句下标会被指令流与行表引用，
    /// 两条字段完全相同的语句也必须各占一条（Kotlin 侧也只有 `+=`，没有 memo）。
    pub fn add_statement(&mut self, stmt: Stmt) -> u32 {
        let i = self.stmts.len() as u32;
        self.stmts.push(stmt);
        i
    }

    /// 段 3 语句池当前条数（= 下一条语句的局部下标）。
    pub fn stmt_count(&self) -> usize {
        self.stmts.len()
    }

    /// 段 3 第 `i` 条语句（局部池下标；越界返回 `None`）。
    pub fn statement(&self, i: u32) -> Option<&Stmt> {
        self.stmts.get(i as usize)
    }

    /// 段 3 段内串池第 `i` 项（`None` / 越界都返回 `None`）。
    pub fn stmt_string(&self, i: u32) -> Option<&str> {
        if i == NONE_REF {
            return None;
        }
        self.stmt_arena.strings.items.get(i as usize).map(|s| s.as_str())
    }

    /// 段 3 节点区（与段 2 **独立**的第二片 arena，下标不跨段）。
    pub fn stmt_nodes(&self) -> &[ExprNode] {
        self.stmt_arena.nodes()
    }

    /// 段 3 池快照（前端池写入的往返自证用；构建器本身只追加不导出）。
    pub fn stmt_pool_snapshot(&self) -> StmtPool {
        StmtPool {
            strings: self.stmt_arena.strings_owned(),
            nodes: self.stmt_arena.nodes_owned(),
            stmts: self.stmts.clone(),
        }
    }

    /// 登记函数原型（`CodeBuilder.kt:2639`），返回函数下标。
    pub fn declare_function(
        &mut self,
        name: &str,
        entry_pc: i32,
        arity: i32,
        slot_count: i32,
        param_names: Vec<String>,
    ) -> Result<u32, String> {
        if self.name_to_index.contains_key(name) {
            return Err(format!("函数重复声明: {name}"));
        }
        let i = self.functions.len();
        self.name_to_index.insert(name.to_string(), i);
        self.functions.push(FuncInfo {
            name: Cow::Owned(name.to_string()),
            entry_pc,
            arity,
            slot_count,
            labels: Vec::new(),
            param_names: param_names.into_iter().map(Cow::Owned).collect(),
        });
        Ok(i as u32)
    }

    /// 函数名 → 下标（未声明返回 -1，`CodeBuilder.functionIndex:2661`）。
    pub fn function_index(&self, name: &str) -> i32 {
        match self.name_to_index.get(name) {
            Some(i) => *i as i32,
            None => -1,
        }
    }

    /// 登记函数内 `$标签`（同名幂等并更新 pc，`FunctionInfo.putLabel`），返回标签下标。
    pub fn declare_label(&mut self, function: u32, name: &str, pc: i32) -> Result<u32, String> {
        let key = uppercase_str(name);
        let f = self
            .functions
            .get_mut(function as usize)
            .ok_or_else(|| format!("函数下标越界: {function}"))?;
        if let Some(slot) = f.labels.iter_mut().find(|(n, _)| n.as_ref() == key) {
            slot.1 = pc;
            return Ok(f
                .labels
                .iter()
                .position(|(n, _)| n.as_ref() == key)
                .unwrap_or(0) as u32);
        }
        f.labels.push((Cow::Owned(key), pc));
        Ok((f.labels.len() - 1) as u32)
    }

    /// 标签名 → 下标（未定义返回 -1，`CodeBuilder.labelIndex:2674`）。
    pub fn label_index(&self, function: u32, name: &str) -> i32 {
        let key = uppercase_str(name);
        self.functions
            .get(function as usize)
            .and_then(|f| f.labels.iter().position(|(n, _)| n.as_ref() == key))
            .map(|i| i as i32)
            .unwrap_or(-1)
    }

    /// 回填帧大小（只抬不降，`CodeBuilder.setFunctionSlots:2679`）。
    pub fn set_function_slots(&mut self, function: u32, slot_count: i32) -> Result<(), String> {
        let f = self
            .functions
            .get_mut(function as usize)
            .ok_or_else(|| format!("函数下标越界: {function}"))?;
        f.slot_count = f.slot_count.max(slot_count);
        Ok(())
    }

    /// 记全局槽用量（`CodeBuilder.noteGlobalSlot:2693`）。
    pub fn note_global_slot(&mut self, slot: i32) -> Result<(), String> {
        if slot < 0 || slot == i32::MAX {
            return Err(format!(
                "全局槽号越界: {slot}（合法范围 0..{}；0x7FFFFFFF 编码后等于 NONE 哨兵）",
                i32::MAX - 1
            ));
        }
        if slot + 1 > self.global_slots {
            self.global_slots = slot + 1;
        }
        Ok(())
    }

    /// 登记调用点实参元数据（空表不登记、同 pc 后者覆盖前者，`CodeBuilder.kt:2655`）。
    ///
    /// 参数按 owned 收下（构建器内部 `'static`）；借用侧用 [`CallSite::to_owned_deep`]
    /// 深拷贝后传入。
    pub fn declare_call_args(&mut self, pc: u32, args: Vec<CallArg<'static>>) {
        if args.is_empty() {
            return;
        }
        if let Some(&i) = self.call_site_index.get(&pc) {
            self.call_args[i].args = args;
            return;
        }
        self.call_site_index.insert(pc, self.call_args.len());
        self.call_args.push(CallSite { pc, args });
    }

    /// 收尾成 `Program`（`CodeBuilder.build:2859`）。`entry_function` 为函数下标。
    ///
    /// 返回 `Program<'static>`（构建器内部全 owned）；`Cow` 的协变性让它可直接当作
    /// `Program<'a>` 使用。
    pub fn build(self, entry_function: u32) -> Result<Program<'static>, String> {
        if self.code.is_empty() {
            return Err("空程序".to_string());
        }
        if entry_function as usize >= self.functions.len() {
            return Err(format!(
                "入口函数下标越界: {entry_function}（函数表 {} 个）",
                self.functions.len()
            ));
        }
        let mut call_args = self.call_args;
        // 写侧按 pc 升序落盘、站点内实参按 position 升序（`ErbcWriter.writeCallArgs:488/:504`）；
        // 这里先排成同一口径，让「构建器产物」与「解码产物」逐字段可比。
        call_args.sort_by_key(|s| s.pc);
        for site in call_args.iter_mut() {
            site.args.sort_by_key(|a| a.position);
        }
        // 跨字段不变量（`CodeBuilder.build:2869`）：arity 是被调帧的实参落位数，必须 <= slotCount。
        for f in &self.functions {
            if f.arity > f.slot_count {
                return Err(format!(
                    "函数 {} 的 arity({}) 大于 slotCount({})：实参复制会越出被调帧（跨字段不变量）",
                    f.name, f.arity, f.slot_count
                ));
            }
        }
        // 段 3 池**移动**出去（PERF-TAIL-1）：`build` 已经拥有 `self`，原实现走
        // `strings_owned()/nodes_owned()` 各克隆一份（全量 120 万串 + 175 万节点）。
        let (stmt_strings, stmt_nodes) = self.stmt_arena.into_parts();
        Ok(Program {
            version: 2,
            strings: self.strings.into_iter().map(Cow::Owned).collect(),
            constants: self.constants,
            exprs: if self.expr_roots.is_empty() {
                None
            } else {
                Some(ExprPool {
                    strings: self.expr_arena.strings.items,
                    nodes: self.expr_arena.nodes,
                    roots: self.expr_roots,
                })
            },
            stmts: if self.stmts.is_empty() {
                None
            } else {
                Some(StmtPool {
                    strings: stmt_strings,
                    nodes: stmt_nodes,
                    stmts: self.stmts,
                })
            },
            functions: self.functions,
            entry_function,
            global_slots: self.global_slots.max(0) as u32,
            code: self.code,
            lines: Some(self.lines),
            call_args,
        })
    }
}

// ---------------------------------------------------------------------------
// 段编码（逐段照 `ErbcWriter`）
// ---------------------------------------------------------------------------

fn encode_string_pool(strings: &[Cow<'_, str>]) -> Option<Vec<u8>> {
    if strings.is_empty() {
        return None;
    }
    let mut out = Out::new();
    write_string_table(&mut out, strings);
    Some(out.into_vec())
}

/// 段内局部串池（`ErbcStringTable`：写入序去重、只做查表）。
#[derive(Debug, Default, Clone)]
/// 段内局部串池的写入序去重（`ErbcStringTable.intern:733`）—— **owned 版**。
///
/// 前端构建器（[`ExprArena`]）用它：节点在构建期就要求串池自成一体（`strings()` 交出
/// `&[String]`）。**编码侧不要用这个**——2,130,435 项池要为每项做两次堆分配（键 + 项
/// 各一份），实测 2.0 s；编码侧走 [`PoolIndex`]（借用，同一哈希量下 ~0.2 s）。
struct LocalPool {
    items: Vec<String>,
    /// PERF-TAIL-1：去重表换 FxHash，并把键从**整串**降成 `FxHash(值)`（与编码侧
    /// [`PoolIndex`]、`LocalStringPool` 同口径）。原实现每个新值要做**两次**堆分配
    /// （`items` 一份 + 索引键一份），段 3 归并期 120 万个新值就是 240 万次分配。
    ///
    /// 碰撞兜底：哈希命中但值不等时**线性扫**本池 —— 池条目数十万到百万，但真正走到
    /// 这条分支的概率近零（64 位哈希），正确性不依赖哈希质量。
    index: crate::fxhash::FxHashMap<u64, u32>,
}

impl LocalPool {
    /// 按值去重（借用入参）：命中返回旧下标，否则克隆一份落池。
    fn intern(&mut self, s: &str) -> u32 {
        let h = crate::fxhash::hash_bytes(s.as_bytes());
        if let Some(&i) = self.index.get(&h) {
            if self.items[i as usize] == s {
                return i;
            }
            if let Some((j, _)) = self.items.iter().enumerate().find(|(_, v)| v.as_str() == s) {
                return j as u32;
            }
        }
        let i = self.items.len() as u32;
        self.items.push(s.to_string());
        self.index.insert(h, i);
        i
    }

    /// 按值去重（**移动**入参）：miss 路径零拷贝零分配。
    fn intern_owned(&mut self, s: String) -> u32 {
        let h = crate::fxhash::hash_bytes(s.as_bytes());
        if let Some(&i) = self.index.get(&h) {
            if self.items[i as usize] == s {
                return i;
            }
            if let Some((j, _)) = self.items.iter().enumerate().find(|(_, v)| **v == s) {
                return j as u32;
            }
        }
        let i = self.items.len() as u32;
        self.items.push(s);
        self.index.insert(h, i);
        i
    }
}

/// 段内局部串池的写入序去重 —— **借用版**（PERF-15，编码侧专用）。
///
/// 键与项都借自模型（`pool.strings` 与节点字段），零 `String` 拷贝。去重口径与
/// [`LocalPool`] 一致（同一个 `str` 值命中同一项），池序仍由「按节点序首次出现」
/// 唯一决定，故写出的字节与 owned 版逐字节相同。
struct PoolIndex<'a> {
    items: Vec<&'a str>,
    /// PERF-13 候选 4：池去重表用 FxHash。段 3 池 2.13 M 项、段 2 池同量级，SipHash13
    /// 在这些短串上是纯开销（实测 preseed 0.38–0.65 s、nodes 0.44 s）；哈希只定桶位，
    /// 池序由 `items` 插入序决定 ⇒ 产物字节不受影响。
    /// PERF-TAIL-2：键从整串降成 `FxHash(串)`，值为 `items` 下标；命中后与
    /// `items[idx]` 比对确认（碰撞走线性兜底，正确性不依赖哈希质量）。
    /// 旧实现每个串要 hash 两次（一次 `get`、一次 `insert`），段 3 的 213 万次
    /// preseed + 106 万次节点串槽实测占 `stmt-enc` 的七成。
    index: crate::fxhash::FxHashMap<u64, u32>,
}

impl<'a> PoolIndex<'a> {
    fn new() -> Self {
        Self {
            items: Vec::new(),
            index: crate::fxhash::FxHashMap::default(),
        }
    }

    /// 已知池项数时预置（PERF-15）：段 3 池 2,130,435 项，不预置要经历 ~21 轮
    /// 扩容 + 全量 rehash（实测占去 preseed 的一半以上）。
    fn with_capacity(n: usize) -> Self {
        Self {
            items: Vec::with_capacity(n),
            index: crate::fxhash::fx_map_with_capacity(n),
        }
    }

    fn intern(&mut self, s: &'a str) -> u32 {
        let h = crate::fxhash::hash_bytes(s.as_bytes());
        if let Some(&i) = self.index.get(&h) {
            if self.items[i as usize] == s {
                return i;
            }
            // 64 位哈希碰撞极罕见，但正确性不能赌：线性确认同值项是否已在池里。
            if let Some((j, _)) = self.items.iter().enumerate().find(|(_, v)| **v == s) {
                return j as u32;
            }
        }
        let i = self.items.len() as u32;
        self.items.push(s);
        self.index.insert(h, i);
        i
    }

    /// **只读**查池：段 3 preseed 之后所有节点串都该在池里，故并行编码节点时用它，
    /// 查不到即报「节点引用池外字符串」（与 [Self::intern] 的漂移判据等价）。
    fn lookup(&self, s: &str) -> Option<u32> {
        let h = crate::fxhash::hash_bytes(s.as_bytes());
        if let Some(&i) = self.index.get(&h) {
            if self.items[i as usize] == s {
                return Some(i);
            }
            if let Some((j, _)) = self.items.iter().enumerate().find(|(_, v)| **v == s) {
                return Some(j as u32);
            }
        }
        None
    }
}

/// 段 2 编码：`u32 nodeCount | u32 rootCount | 局部串池 | 节点记录 | rootIdx[rootCount]`
/// （`ErbcWriter.writeExpressions:338-358`）。
///
/// 局部串池在这里**现导出**：节点里存的是字符串值，池序由「按节点序逐个写记录时首次出现」
/// 唯一决定 —— 与原实现的 `RecordSink.intern` 同序（命中 memo 的子树原样不重写），
/// 所以「字节 → 模型 → 字节」逐字节相同。
fn encode_expr_pool(pool: &ExprPool) -> Result<Vec<u8>, String> {
    let mut strings = PoolIndex::new();
    // 先按原池序预置（见 `ExprPool` 的 KDoc：池序不必是首现序），再逐节点写记录。
    for s in &pool.strings {
        strings.intern(s);
    }
    let mut nodes = Out::new();
    for node in &pool.nodes {
        write_expr_node(&mut nodes, node, &mut strings)?;
    }
    let mut table = Out::new();
    write_string_table(&mut table, &strings.items);
    if strings.items.len() != pool.strings.len() {
        return Err(format!(
            "段 2 串池漂移：原池 {} 项，按节点重导出后 {} 项（节点引用了池外字符串）",
            pool.strings.len(),
            strings.items.len()
        ));
    }
    let mut out = Out::new();
    out.u32(pool.nodes.len() as u32);
    out.u32(pool.roots.len() as u32);
    out.extend(table.as_slice());
    out.extend(nodes.as_slice());
    for r in &pool.roots {
        out.u32(*r);
    }
    Ok(out.into_vec())
}

/// 单个表达式节点记录（逐标签照 `ErbcWriter.writeNode:745-874`，行/列恒在尾部）。
fn write_expr_node<'a>(
    out: &mut Out,
    node: &'a ExprNode,
    strings: &mut PoolIndex<'a>,
) -> Result<(), String> {
    write_expr_node_with(out, node, &mut |s| Ok(strings.intern(s)))
}

/// [write_expr_node] 的可注入串槽版：串池查找交由 `intern` 回调，便于段 3 在
/// preseed 完成后**只读共享**同一张池、把节点区并行编码（PERF-TAIL-2）。
fn write_expr_node_with<'a>(
    out: &mut Out,
    node: &'a ExprNode,
    intern: &mut dyn FnMut(&'a str) -> Result<u32, String>,
) -> Result<(), String> {
    let pos = |out: &mut Out, line: i32, col: i32| {
        out.i32(line);
        out.i32(col);
    };
    match node {
        ExprNode::IntLiteral { value, line, col } => {
            out.u8(1);
            out.i64(*value);
            pos(out, *line, *col);
        }
        ExprNode::StrLiteral { value, line, col } => {
            out.u8(2);
            out.u32(intern(value)?);
            pos(out, *line, *col);
        }
        ExprNode::NullTerm { is_int, line, col } => {
            out.u8(3);
            out.u8(u8::from(*is_int));
            pos(out, *line, *col);
        }
        ExprNode::VarRef {
            name,
            sub_key,
            operand_type,
            is_no_arg,
            is_const,
            indices,
            line,
            col,
        } => {
            out.u8(4);
            out.u32(intern(name)?);
            out.u32(match sub_key {
                Some(k) => intern(k)?,
                None => NONE as u32,
            });
            out.u8(*operand_type);
            let mut flags = 0u8;
            if *is_no_arg {
                flags |= 1;
            }
            if *is_const {
                flags |= 2;
            }
            out.u8(flags);
            out.u32(indices.len() as u32);
            for i in indices {
                out.u32(*i);
            }
            pos(out, *line, *col);
        }
        ExprNode::KeywordIndexArg {
            expr,
            var_name,
            dim,
            line,
            col,
        } => {
            out.u8(5);
            out.u32(*expr);
            out.u32(intern(var_name)?);
            out.i32(*dim);
            pos(out, *line, *col);
        }
        ExprNode::FuncCall {
            name,
            operand_type,
            args,
            line,
            col,
        } => {
            out.u8(6);
            out.u32(intern(name)?);
            out.u8(*operand_type);
            out.u32(args.len() as u32);
            for a in args {
                out.u32(*a);
            }
            pos(out, *line, *col);
        }
        ExprNode::Unary { op, operand, line, col } => {
            out.u8(7);
            out.u32(intern(op)?);
            out.u32(*operand);
            pos(out, *line, *col);
        }
        ExprNode::UnaryAfter { op, operand, line, col } => {
            out.u8(8);
            out.u32(intern(op)?);
            out.u32(*operand);
            pos(out, *line, *col);
        }
        ExprNode::Binary {
            op,
            left,
            right,
            operand_type,
            line,
            col,
        } => {
            out.u8(9);
            out.u32(intern(op)?);
            out.u32(*left);
            out.u32(*right);
            out.u8(*operand_type);
            pos(out, *line, *col);
        }
        ExprNode::Ternary {
            cond,
            if_true,
            if_false,
            operand_type,
            line,
            col,
        } => {
            out.u8(10);
            out.u32(*cond);
            out.u32(*if_true);
            out.u32(*if_false);
            out.u8(*operand_type);
            pos(out, *line, *col);
        }
        ExprNode::FormString { parts, line, col } => {
            out.u8(11);
            out.u32(parts.len() as u32);
            for part in parts {
                match part {
                    FormPart::Text(text) => {
                        out.u8(1);
                        out.u32(intern(text)?);
                    }
                    FormPart::Embedded { ast, conv } => {
                        out.u8(2);
                        out.u32(*ast);
                        match conv {
                            FormConv::Curly { width, align_left } => {
                                out.u8(1);
                                out.u32(width.unwrap_or(NONE as u32));
                                out.u8(u8::from(*align_left));
                            }
                            FormConv::Percent { width, align_left } => {
                                out.u8(2);
                                out.u32(width.unwrap_or(NONE as u32));
                                out.u8(u8::from(*align_left));
                            }
                            FormConv::YenAt { if_true, if_false } => {
                                out.u8(3);
                                out.u32(*if_true);
                                out.u32(*if_false);
                            }
                        }
                    }
                }
            }
            pos(out, *line, *col);
        }
        ExprNode::FloatLiteral { bits, line, col } => {
            out.u8(12);
            out.i64(*bits);
            pos(out, *line, *col);
        }
    }
    Ok(())
}

/// 段 2 解码：节点记录区的边界是「段尾 − 4×rootCount」，逐标签读到正好吃完
/// （`rewrite::encode_expressions:337-370` 的同一判据）。
fn read_expr_pool(body: &[u8]) -> Result<ExprPool, String> {
    let mut c = Cur::new(body);
    let node_count = c.u32()? as usize;
    let root_count = c.u32()? as usize;
    // 段 2 的节点保持 owned（`ExprNode` 不借用），局部池串在此落成 `String`。
    let strings: Vec<String> = read_string_table(&mut c)?
        .into_iter()
        .map(str::to_string)
        .collect();
    let roots_len = root_count
        .checked_mul(4)
        .ok_or_else(|| format!("段 2 根表条数 {root_count} × 4 溢出"))?;
    if body.len() < c.at + roots_len {
        return Err(format!("段 2 长度 {} 装不下节点区 + 根表", body.len()));
    }
    let node_end = body.len() - roots_len;
    let mut nodes = Vec::with_capacity(node_count);
    for i in 0..node_count {
        let node = read_expr_node(&mut c, &strings)
            .map_err(|e| format!("段 2 第 {i}/{node_count} 个节点：{e}"))?;
        nodes.push(node);
    }
    if c.at != node_end {
        return Err(format!(
            "段 2 节点记录区错位：读完 {node_count} 个节点在 {}，根表应始于 {node_end}",
            c.at
        ));
    }
    let mut roots = Vec::with_capacity(root_count);
    for _ in 0..root_count {
        roots.push(c.u32()?);
    }
    if !c.rest().is_empty() {
        return Err(format!("段 2 尾部多出 {} 字节", c.rest().len()));
    }
    let pool = ExprPool { strings, nodes, roots };
    pool.validate()?;
    Ok(pool)
}

fn read_expr_node(c: &mut Cur, strings: &[String]) -> Result<ExprNode, String> {
    let tag = c.take(1)?[0];
    let s = |idx: u32| -> Result<String, String> {
        strings
            .get(idx as usize)
            .cloned()
            .ok_or_else(|| format!("局部串池下标 {idx} 越界（共 {} 项）", strings.len()))
    };
    let node = match tag {
        1 => ExprNode::IntLiteral {
            value: c.i64()?,
            line: c.i32()?,
            col: c.i32()?,
        },
        2 => {
            let idx = c.u32()?;
            ExprNode::StrLiteral {
                value: s(idx)?,
                line: c.i32()?,
                col: c.i32()?,
            }
        }
        3 => ExprNode::NullTerm {
            is_int: c.take(1)?[0] != 0,
            line: c.i32()?,
            col: c.i32()?,
        },
        4 => {
            let name = s(c.u32()?)?;
            let sub_idx = c.u32()? as i32;
            let sub_key = if sub_idx == NONE {
                None
            } else {
                Some(s(sub_idx as u32)?)
            };
            let operand_type = c.take(1)?[0];
            let flags = c.take(1)?[0];
            if flags & !0x03 != 0 {
                return Err(format!("VAR_REF 标志位 0x{flags:02x} 含未定义位"));
            }
            let n = c.u32()? as usize;
            let mut indices = Vec::with_capacity(n);
            for _ in 0..n {
                indices.push(c.u32()?);
            }
            ExprNode::VarRef {
                name,
                sub_key,
                operand_type,
                is_no_arg: flags & 1 != 0,
                is_const: flags & 2 != 0,
                indices,
                line: c.i32()?,
                col: c.i32()?,
            }
        }
        5 => {
            let expr = c.u32()?;
            let var_name = s(c.u32()?)?;
            ExprNode::KeywordIndexArg {
                expr,
                var_name,
                dim: c.i32()?,
                line: c.i32()?,
                col: c.i32()?,
            }
        }
        6 => {
            let name = s(c.u32()?)?;
            let operand_type = c.take(1)?[0];
            let n = c.u32()? as usize;
            let mut args = Vec::with_capacity(n);
            for _ in 0..n {
                args.push(c.u32()?);
            }
            ExprNode::FuncCall {
                name,
                operand_type,
                args,
                line: c.i32()?,
                col: c.i32()?,
            }
        }
        7 | 8 => {
            let op = s(c.u32()?)?;
            let operand = c.u32()?;
            let line = c.i32()?;
            let col = c.i32()?;
            if tag == 7 {
                ExprNode::Unary { op, operand, line, col }
            } else {
                ExprNode::UnaryAfter { op, operand, line, col }
            }
        }
        9 => ExprNode::Binary {
            op: s(c.u32()?)?,
            left: c.u32()?,
            right: c.u32()?,
            operand_type: c.take(1)?[0],
            line: c.i32()?,
            col: c.i32()?,
        },
        10 => ExprNode::Ternary {
            cond: c.u32()?,
            if_true: c.u32()?,
            if_false: c.u32()?,
            operand_type: c.take(1)?[0],
            line: c.i32()?,
            col: c.i32()?,
        },
        11 => {
            let n = c.u32()? as usize;
            let mut parts = Vec::with_capacity(n);
            for _ in 0..n {
                let part = c.take(1)?[0];
                parts.push(match part {
                    1 => FormPart::Text(s(c.u32()?)?),
                    2 => {
                        let ast = c.u32()?;
                        let conv_tag = c.take(1)?[0];
                        let conv = match conv_tag {
                            1 | 2 => {
                                let width = c.u32()? as i32;
                                let width = if width == NONE { None } else { Some(width as u32) };
                                let align_left = c.take(1)?[0] != 0;
                                if conv_tag == 1 {
                                    FormConv::Curly { width, align_left }
                                } else {
                                    FormConv::Percent { width, align_left }
                                }
                            }
                            3 => FormConv::YenAt {
                                if_true: c.u32()?,
                                if_false: c.u32()?,
                            },
                            other => return Err(format!("未知格式转换标签 {other}")),
                        };
                        FormPart::Embedded { ast, conv }
                    }
                    other => return Err(format!("未知格式部件标签 {other}")),
                });
            }
            ExprNode::FormString {
                parts,
                line: c.i32()?,
                col: c.i32()?,
            }
        }
        12 => ExprNode::FloatLiteral {
            bits: c.i64()?,
            line: c.i32()?,
            col: c.i32()?,
        },
        other => return Err(format!("未知表达式标签 {other}")),
    };
    Ok(node)
}

// ---------------------------------------------------------------------------
// 段 3 语句池：编码
// ---------------------------------------------------------------------------

/// 段 3 正文：`u32 节点数 | u32 语句数 | 串池 | 节点记录区 | 语句记录区`（`ErbcWriter.kt:360-391`）。
///
/// 串池与节点区的关系与段 2 完全同构（池序原样预置、节点里存字符串值、末尾做漂移校验）；
/// 差别只在这里额外多一层「语句记录区」，且记录**不去重**。
fn encode_stmt_pool(pool: &StmtPool) -> Result<Vec<u8>, String> {
    let mut tm = crate::timing::Timing::from_env("stmt-enc");
    let mut strings = PoolIndex::with_capacity(pool.strings.len());
    for s in &pool.strings {
        strings.intern(s);
    }
    tm.lap("preseed");
    // PERF-TAIL-2：preseed 之后池已封闭，106 万条节点记录只做**查表**（不再新增串），
    // 故可只读共享 `strings`、分块并行写。逐条字节与串行版逐位相同，池序不动。
    let total_nodes = pool.nodes.len();
    let jobs = crate::pipeline::default_jobs().max(1);
    const MIN_NODE_CHUNK: usize = 4096;
    let node_chunk = ((total_nodes + jobs - 1) / jobs).max(MIN_NODE_CHUNK);
    let node_chunks: Vec<&[_]> = pool.nodes.chunks(node_chunk).collect();
    let parts = crate::pipeline::map_preserving_order(
        &node_chunks,
        jobs.min(node_chunks.len()),
        |_| (),
        |ci, chunk| -> Result<Vec<u8>, String> {
            let mut out = Out::new();
            for (i, node) in chunk.iter().enumerate() {
                let gi = ci * node_chunk + i;
                write_expr_node_with(&mut out, node, &mut |s| {
                    strings.lookup(s).ok_or_else(|| {
                        format!("段 3 第 {gi}/{total_nodes} 个节点引用池外字符串 {s:?}")
                    })
                })
                .map_err(|e| format!("段 3 第 {gi}/{total_nodes} 个节点：{e}"))?;
            }
            Ok(out.into_vec())
        },
    )?;
    let mut nodes = Vec::with_capacity(parts.iter().map(Vec::len).sum::<usize>());
    for part in parts {
        nodes.extend_from_slice(&part);
    }
    tm.lap("nodes");
    let mut table = Out::new();
    write_string_table(&mut table, &strings.items);
    tm.lap("table");
    if strings.items.len() != pool.strings.len() {
        return Err(format!(
            "段 3 串池漂移：原池 {} 项，按节点重导出后 {} 项（节点引用了池外字符串）",
            pool.strings.len(),
            strings.items.len()
        ));
    }
    let (entries, _) = encode_stmt_records(pool)?;
    tm.lap("records");
    let mut out = Out::with_capacity(8 + table.len() + nodes.len() + entries.len());
    out.u32(pool.nodes.len() as u32);
    out.u32(pool.stmts.len() as u32);
    out.extend(table.as_slice());
    out.extend(nodes.as_slice());
    out.extend(entries.as_slice());
    tm.lap("assemble");
    tm.report();
    Ok(out.into_vec())
}

/// 段 3 **记录区**的字节 + 每条记录相对记录区起点的偏移（`program.stmt.idx` 的数据源）。
///
/// 偏移的取法 = Kotlin 写侧 `ErbcWriter.writeStatements` 里「写每条记录前 `entries.size`」，
/// 这正是 `StmtOffsetSidecar.kt:24-27` 所说的「构建期就已知的常量」。因此本函数与
/// [encode_stmt_pool] 必须出自**同一段** [write_stmt] 循环：偏移是记录区字节的投影，
/// 两份各自编码会让侧车与产物在「某条记录长度算错」时悄悄错位。
///
/// 返回 `(记录区字节, 偏移表)`；偏移表长度 == `pool.stmts.len()`，首条恒 0，
/// 记录区长度即 `StmtOffsetSidecar.kt:42` 的 `recordBytes`。
pub fn encode_stmt_records(pool: &StmtPool) -> Result<(Vec<u8>, Vec<u32>), String> {
    // PERF-TAIL-2：记录区是 205 万条**互相独立**的定长/变长记录顺序写（实测 1.1–1.2 s，
    // 占 encode 的 60%）。`write_stmt` 只吃 `&mut Out` 与 `&Stmt`，没有跨记录共享状态，
    // 故可分块并行；每块自带 Out + 块内偏移，最后按块序拼接、偏移加块起点即可。
    // 字节序与单线程版逐位相同（只是把同一条循环切成几段），`program.stmt.idx` 的偏移
    // 因此也逐位相同 —— 四件套 sha 是这条改动的硬回归闸。
    let total = pool.stmts.len();
    let jobs = crate::pipeline::default_jobs().max(1);
    const MIN_CHUNK: usize = 2048; // 别为了并行把 2 万条切得过于碎
    let chunk_len = ((total + jobs - 1) / jobs).max(MIN_CHUNK);
    let chunks: Vec<&[_]> = pool.stmts.chunks(chunk_len).collect();
    let parts = crate::pipeline::map_preserving_order(
        &chunks,
        jobs.min(chunks.len()),
        |_| (),
        |ci, chunk| -> Result<(Vec<u8>, Vec<u32>), String> {
            let mut out = Out::new();
            let mut offsets = Vec::with_capacity(chunk.len());
            for (i, st) in chunk.iter().enumerate() {
                let gi = ci * chunk_len + i;
                let at = u32::try_from(out.len()).map_err(|_| {
                    format!("段 3 记录区超过 4 GiB（第 {gi} 条前已写 {} 字节）", out.len())
                })?;
                offsets.push(at);
                write_stmt(&mut out, st)
                    .map_err(|e| format!("段 3 第 {gi}/{total} 条语句：{e}"))?;
            }
            Ok((out.into_vec(), offsets))
        },
    )?;

    let total_len: usize = parts.iter().map(|(bytes, _)| bytes.len()).sum();
    let mut entries = Vec::with_capacity(total_len);
    let mut offsets = Vec::with_capacity(total);
    let mut base: u64 = 0;
    for (bytes, offs) in parts {
        for rel in offs {
            let abs = u32::try_from(base + rel as u64).map_err(|_| {
                format!("段 3 记录区超过 4 GiB（块起点 {base} + 块内偏移 {rel}）")
            })?;
            offsets.push(abs);
        }
        entries.extend_from_slice(&bytes);
        base += bytes.len() as u64;
    }
    debug_assert_eq!(offsets.len(), total);
    Ok((entries, offsets))
}

/// 段 3 正文「模型 → 字节 → 模型」自证（前端池写入的过程判据）。
///
/// 只走本段，不碰整份容器：前端构造出的 `StmtPool` 重新编码再解码，两份模型必须逐字段相等。
/// 这是「构建器写出的池自洽」的证明，与基线逐条对拍是**两件事**（后者还依赖编译序与符号表）。
pub fn stmt_pool_roundtrip(pool: &StmtPool) -> Result<StmtPool, String> {
    read_stmt_pool(&encode_stmt_pool(pool)?)
}

fn write_cases(o: &mut Out, items: &[CaseItem]) {
    o.u32(items.len() as u32);
    for it in items {
        o.u8(it.kind);
        o.u32(it.left);
        o.u32(it.right);
        o.u32(it.op);
    }
}

/// 一条语句记录（`ErbcWriter.writeStatement:1186-1275`）。
fn write_stmt(o: &mut Out, s: &Stmt) -> Result<(), String> {
    o.u8(s.tag);
    o.i32(s.line);
    o.u32(s.raw);
    o.u32(s.code);
    match &s.body {
        StmtBody::NoFields => {}
        StmtBody::Print { arg_type, bits, flag } => {
            o.u32(*arg_type);
            o.u16(*bits);
            o.i32(*flag);
        }
        StmtBody::Assign { dest, op } => {
            o.u32(*dest);
            o.u32(*op);
        }
        StmtBody::One(x) => o.u32(*x),
        StmtBody::If { cond, single } => {
            o.u32(*cond);
            o.u8(*single);
        }
        StmtBody::Case(items) => write_cases(o, items),
        StmtBody::Returns(v) => {
            o.u32(v.len() as u32);
            for x in v {
                o.u32(*x);
            }
        }
        StmtBody::FuncLabel {
            name,
            strings,
            none,
        } => {
            o.u32(*name);
            o.u32(strings.len() as u32);
            for x in strings {
                o.u32(*x);
            }
            o.u8(*none);
        }
        StmtBody::GotoLabel { name, none } => {
            o.u32(*name);
            o.u8(*none);
        }
        StmtBody::Sharp {
            keyword,
            values,
            name,
            is_string,
            none,
        } => {
            o.u32(*keyword);
            o.u32(values.len() as u32);
            for v in values {
                o.i64(*v);
            }
            o.u32(*name);
            o.u8(*is_string);
            o.u8(*none);
        }
    }
    // 34/35/36 的类字段已自带 `ArgTag.NONE`；其余落一条真实参数记录（缺省写 `NONE`）。
    if !(34..=36).contains(&s.tag) {
        match &s.arg {
            Some(a) => write_arg(o, a)?,
            None => o.u8(0),
        }
    }
    Ok(())
}

/// 参数记录：`u8 tag | u8 header | [u32 constStr | i64 constInt] | 类字段`
/// （`ErbcWriter.constPreamble:709-722` + `writeArgument:889-1142`）。
fn write_arg(o: &mut Out, a: &Arg) -> Result<(), String> {
    o.u8(a.tag);
    if a.tag == 0 {
        return Ok(());
    }
    if a.is_const && a.konst.is_none() {
        return Err("参数标了 isConst 却没有常量载荷（header bit0 恒伴随 bit1）".to_string());
    }
    let mut header = 0u8;
    if a.is_const {
        header |= 1;
    }
    if a.konst.is_some() {
        header |= 2;
    }
    o.u8(header);
    if let Some((idx, val)) = a.konst {
        o.u32(idx);
        o.i64(val);
    }
    match &a.body {
        ArgBody::Void => {}
        ArgBody::One(x) => o.u32(*x),
        ArgBody::ExprList(v) => {
            o.u32(v.len() as u32);
            for x in v {
                o.u32(*x);
            }
        }
        ArgBody::Types(v) => {
            o.u32(v.len() as u32);
            for (t, x) in v {
                o.u8(*t);
                o.u32(*x);
            }
        }
        ArgBody::VarArray { name, array, tail } => {
            o.u32(*name);
            o.u32(array.len() as u32);
            for x in array {
                o.i32(*x);
            }
            o.u32(*tail);
        }
        ArgBody::Bit { dest, exprs } => {
            o.u32(*dest);
            o.u32(exprs.len() as u32);
            for x in exprs {
                o.u32(*x);
            }
        }
        ArgBody::Cases(items) => write_cases(o, items),
        ArgBody::Ref {
            ref_name,
            src_name,
            src_term,
            by_name,
        } => {
            o.u32(*ref_name);
            o.u32(*src_name);
            o.u32(*src_term);
            o.u8(*by_name);
        }
        ArgBody::ArraySort { dest, sort, a, b } => {
            o.u32(*dest);
            o.u8(*sort);
            o.u32(*a);
            o.u32(*b);
        }
        ArgBody::Call { name, args, params } => {
            o.u32(*name);
            for v in [args, params] {
                o.u32(v.len() as u32);
                for x in v {
                    o.u32(*x);
                }
            }
        }
        ArgBody::DtColumn { dt, column, cols, exprs } => {
            o.u32(*dt);
            o.u32(*column);
            o.u32(cols.len() as u32);
            for c in cols {
                o.u8(*c);
            }
            o.u32(exprs.len() as u32);
            for x in exprs {
                o.u32(*x);
            }
        }
        ArgBody::PrintImg { name, nameb, namem, parts } => {
            o.u32(*name);
            o.u32(*nameb);
            o.u32(*namem);
            match parts {
                None => o.u32(u32::MAX),
                Some(v) => {
                    o.u32(v.len() as u32);
                    for (x, px) in v {
                        o.u32(*x);
                        o.u8(*px);
                    }
                }
            }
        }
        ArgBody::Shape(v) => {
            o.u32(v.len() as u32);
            for (x, px) in v {
                o.u32(*x);
                o.u8(*px);
            }
        }
        ArgBody::SaveVar { term, sav_mes, strings } => {
            o.u32(*term);
            o.u32(*sav_mes);
            o.u32(strings.len() as u32);
            for x in strings {
                o.u32(*x);
            }
        }
        ArgBody::Set { dest, term, add_const } => {
            o.u32(*dest);
            o.u32(*term);
            o.u8(*add_const);
        }
        ArgBody::SetArray { dest, exprs, ints, strs } => {
            o.u32(*dest);
            o.u32(exprs.len() as u32);
            for x in exprs {
                o.u32(*x);
            }
            match ints {
                None => o.u32(u32::MAX),
                Some(v) => {
                    o.u32(v.len() as u32);
                    for x in v {
                        o.i64(*x);
                    }
                }
            }
            match strs {
                None => o.u32(u32::MAX),
                Some(v) => {
                    o.u32(v.len() as u32);
                    for x in v {
                        o.u32(*x);
                    }
                }
            }
        }
        ArgBody::SortChara { key, order } => {
            o.u32(*key);
            o.u8(*order);
        }
        ArgBody::Times { dest, value } => {
            o.u32(*dest);
            o.i64(*value);
        }
        ArgBody::HtmlLineEnd { term, line_end } => {
            o.u32(*term);
            o.u32(*line_end);
        }
        ArgBody::U32x2(v) => {
            for x in v {
                o.u32(*x);
            }
        }
        ArgBody::U32x3(v) => {
            for x in v {
                o.u32(*x);
            }
        }
        ArgBody::U32x4(v) => {
            for x in v {
                o.u32(*x);
            }
        }
        ArgBody::U32x5(v) => {
            for x in v {
                o.u32(*x);
            }
        }
        ArgBody::U32x6(v) => {
            for x in v {
                o.u32(*x);
            }
        }
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 段 3 语句池：解码
// ---------------------------------------------------------------------------

fn read_stmt_pool(body: &[u8]) -> Result<StmtPool, String> {
    let mut c = Cur::new(body);
    let node_count = c.u32()? as usize;
    let stmt_count = c.u32()? as usize;
    // 段 3 的节点保持 owned，局部池串在此落成 `String`（与段 2 同口径）。
    let strings: Vec<String> = read_string_table(&mut c)?
        .into_iter()
        .map(str::to_string)
        .collect();
    let mut nodes = Vec::with_capacity(node_count.min(1 << 20));
    for i in 0..node_count {
        nodes.push(
            read_expr_node(&mut c, &strings)
                .map_err(|e| format!("段 3 第 {i}/{node_count} 个节点：{e}"))?,
        );
    }
    let mut stmts = Vec::with_capacity(stmt_count.min(1 << 20));
    for i in 0..stmt_count {
        stmts.push(read_stmt(&mut c, i).map_err(|e| format!("段 3 第 {i}/{stmt_count} 条语句：{e}"))?);
    }
    if !c.rest().is_empty() {
        return Err(format!("段 3 记录区尾部多出 {} 字节", c.rest().len()));
    }
    let pool = StmtPool { strings, nodes, stmts };
    // 读期 fail-closed：与段 2 `read_expr_pool` 对称，节点子引用后序 / 语句标签 / 参数标签
    // 结构校验在装载期就拒，不推迟到编码期。`StmtPool::validate()` 只读本池节点/语句，
    // 不依赖表达式池或其它池，故可在此收尾处统一校验。
    pool.validate()?;
    Ok(pool)
}

fn read_cases(c: &mut Cur) -> Result<Vec<CaseItem>, String> {
    let n = c.u32()? as usize;
    let mut v = Vec::with_capacity(n);
    for _ in 0..n {
        v.push(CaseItem {
            kind: c.u8()?,
            left: c.u32()?,
            right: c.u32()?,
            op: c.u32()?,
        });
    }
    Ok(v)
}

fn read_u32_list(c: &mut Cur) -> Result<Vec<u32>, String> {
    let n = c.u32()? as usize;
    let mut v = Vec::with_capacity(n);
    for _ in 0..n {
        v.push(c.u32()?);
    }
    Ok(v)
}

fn read_stmt(c: &mut Cur, idx: usize) -> Result<Stmt, String> {
    let tag = c.u8()?;
    let line = c.i32()?;
    let raw = c.u32()?;
    let code = c.u32()?;
    let body = match tag {
        1 | 3 | 8 | 10 | 13 | 14 | 17 | 18 | 19 | 20 | 21 | 22 | 24 | 25 | 27 | 28 | 29 | 30 | 31 => {
            StmtBody::NoFields
        }
        2 => StmtBody::Print {
            arg_type: c.u32()?,
            bits: c.u16()?,
            flag: c.i32()?,
        },
        4 => StmtBody::Assign {
            dest: c.u32()?,
            op: c.u32()?,
        },
        5 | 6 | 7 | 9 | 12 | 15 | 23 | 26 | 33 | 37 => StmtBody::One(c.u32()?),
        11 => StmtBody::If {
            cond: c.u32()?,
            single: c.u8()?,
        },
        16 => StmtBody::Case(read_cases(c)?),
        32 => StmtBody::Returns(read_u32_list(c)?),
        34 => StmtBody::FuncLabel {
            name: c.u32()?,
            strings: read_u32_list(c)?,
            none: c.u8()?,
        },
        35 => StmtBody::GotoLabel {
            name: c.u32()?,
            none: c.u8()?,
        },
        36 => StmtBody::Sharp {
            keyword: c.u32()?,
            values: {
                let n = c.u32()? as usize;
                let mut v = Vec::with_capacity(n);
                for _ in 0..n {
                    v.push(c.i64()?);
                }
                v
            },
            name: c.u32()?,
            is_string: c.u8()?,
            none: c.u8()?,
        },
        other => return Err(format!("第 {idx} 条语句的标签 {other} 不在 1..=37")),
    };
    let arg = if (34..=36).contains(&tag) {
        None
    } else {
        Some(read_arg(c, idx)?)
    };
    Ok(Stmt {
        tag,
        line,
        raw,
        code,
        body,
        arg,
    })
}

fn read_arg(c: &mut Cur, idx: usize) -> Result<Arg, String> {
    let tag = c.u8()?;
    if tag == 0 {
        return Ok(Arg::none());
    }
    if tag > 47 {
        return Err(format!("第 {idx} 条语句的参数标签 {tag} 不在 0..=47"));
    }
    let header = c.u8()?;
    if header & !0x03 != 0 {
        return Err(format!("第 {idx} 条语句的参数 header 出现保留位: {header:#04x}"));
    }
    let is_const = header & 1 != 0;
    let konst = if header & 2 != 0 {
        Some((c.u32()?, c.i64()?))
    } else {
        None
    };
    if is_const && konst.is_none() {
        return Err(format!("第 {idx} 条语句的参数标了 isConst 却无载荷（header={header:#04x}）"));
    }
    let body = match tag {
        1 => ArgBody::Void,
        2 | 9 | 10 | 12 | 26 | 45 => ArgBody::One(c.u32()?),
        3 | 33 => ArgBody::ExprList(read_u32_list(c)?),
        4 => {
            let n = c.u32()? as usize;
            let mut v = Vec::with_capacity(n);
            for _ in 0..n {
                v.push((c.u8()?, c.u32()?));
            }
            ArgBody::Types(v)
        }
        5 | 6 => {
            let name = c.u32()?;
            let n = c.u32()? as usize;
            let mut array = Vec::with_capacity(n);
            for _ in 0..n {
                array.push(c.i32()?);
            }
            ArgBody::VarArray {
                name,
                array,
                tail: c.u32()?,
            }
        }
        7 => {
            let dest = c.u32()?;
            ArgBody::Bit {
                dest,
                exprs: read_u32_list(c)?,
            }
        }
        8 => ArgBody::Cases(read_cases(c)?),
        11 => ArgBody::Ref {
            ref_name: c.u32()?,
            src_name: c.u32()?,
            src_term: c.u32()?,
            by_name: c.u8()?,
        },
        15 => ArgBody::ArraySort {
            dest: c.u32()?,
            sort: c.u8()?,
            a: c.u32()?,
            b: c.u32()?,
        },
        19 | 20 | 21 => ArgBody::Call {
            name: c.u32()?,
            args: read_u32_list(c)?,
            params: read_u32_list(c)?,
        },
        24 => ArgBody::DtColumn {
            dt: c.u32()?,
            column: c.u32()?,
            cols: {
                let n = c.u32()? as usize;
                let mut v = Vec::with_capacity(n);
                for _ in 0..n {
                    v.push(c.u8()?);
                }
                v
            },
            exprs: read_u32_list(c)?,
        },
        31 => {
            let name = c.u32()?;
            let nameb = c.u32()?;
            let namem = c.u32()?;
            let p = c.u32()?;
            let parts = if p == u32::MAX {
                None
            } else {
                let n = p as usize;
                let mut v = Vec::with_capacity(n);
                for _ in 0..n {
                    v.push((c.u32()?, c.u8()?));
                }
                Some(v)
            };
            ArgBody::PrintImg {
                name,
                nameb,
                namem,
                parts,
            }
        }
        32 => {
            let n = c.u32()? as usize;
            let mut v = Vec::with_capacity(n);
            for _ in 0..n {
                v.push((c.u32()?, c.u8()?));
            }
            ArgBody::Shape(v)
        }
        35 => ArgBody::SaveVar {
            term: c.u32()?,
            sav_mes: c.u32()?,
            strings: read_u32_list(c)?,
        },
        36 => ArgBody::Set {
            dest: c.u32()?,
            term: c.u32()?,
            add_const: c.u8()?,
        },
        37 => {
            let dest = c.u32()?;
            let exprs = read_u32_list(c)?;
            let ci = c.u32()?;
            let ints = if ci == u32::MAX {
                None
            } else {
                let n = ci as usize;
                let mut v = Vec::with_capacity(n);
                for _ in 0..n {
                    v.push(c.i64()?);
                }
                Some(v)
            };
            let cs = c.u32()?;
            let strs = if cs == u32::MAX {
                None
            } else {
                Some(read_u32_list_n(c, cs as usize)?)
            };
            ArgBody::SetArray {
                dest,
                exprs,
                ints,
                strs,
            }
        }
        38 => ArgBody::SortChara { key: c.u32()?, order: c.u8()? },
        43 | 46 => ArgBody::Times {
            dest: c.u32()?,
            value: c.i64()?,
        },
        47 => ArgBody::HtmlLineEnd {
            term: c.u32()?,
            line_end: c.u32()?,
        },
        17 | 23 | 27 | 34 | 40 | 41 => ArgBody::U32x2([c.u32()?, c.u32()?]),
        13 | 16 | 28 | 29 | 30 => ArgBody::U32x3([c.u32()?, c.u32()?, c.u32()?]),
        22 | 25 | 39 | 44 => ArgBody::U32x4([c.u32()?, c.u32()?, c.u32()?, c.u32()?]),
        14 | 18 => ArgBody::U32x5([
            c.u32()?,
            c.u32()?,
            c.u32()?,
            c.u32()?,
            c.u32()?,
        ]),
        42 => ArgBody::U32x6([
            c.u32()?,
            c.u32()?,
            c.u32()?,
            c.u32()?,
            c.u32()?,
            c.u32()?,
        ]),
        other => return Err(format!("第 {idx} 条语句的参数标签 {other} 不在 0..=47")),
    };
    Ok(Arg {
        tag,
        is_const,
        konst,
        body,
    })
}

/// `u32 条数已读，跟 n×u32`（`SP_SET_ARRAY` 的串列复用同一布局）。
fn read_u32_list_n(c: &mut Cur, n: usize) -> Result<Vec<u32>, String> {
    let mut v = Vec::with_capacity(n);
    for _ in 0..n {
        v.push(c.u32()?);
    }
    Ok(v)
}

fn encode_constants(constants: &[i64]) -> Option<Vec<u8>> {
    if constants.is_empty() {
        return None;
    }
    let mut out = Out::new();
    out.u32(constants.len() as u32);
    out.u32(0); // doubleCount：v1 恒 0
    for v in constants {
        out.i64(*v);
    }
    Some(out.into_vec())
}

fn encode_functions(program: &Program<'_>) -> Result<Vec<u8>, String> {
    let mut table: Vec<String> = Vec::new();
    let mut index: HashMap<String, u32> = HashMap::new();
    let mut recs = Out::new();
    for f in &program.functions {
        let name_idx = intern(&mut table, &mut index, &f.name);
        recs.u32(name_idx);
        recs.i32(f.entry_pc);
        recs.i32(f.arity);
        recs.i32(f.slot_count);
        recs.u32(0); // 函数标志：v1 恒 0
        recs.u32(f.labels.len() as u32);
        for (name, pc) in &f.labels {
            let i = intern(&mut table, &mut index, name);
            recs.u32(i);
            recs.i32(*pc);
        }
    }
    let mut pool = Out::new();
    write_string_table(&mut pool, &table);
    let mut out = Out::new();
    out.u32(program.functions.len() as u32);
    out.u32(program.entry_function);
    out.u32(program.global_slots);
    out.extend(pool.as_slice());
    out.extend(recs.as_slice());
    Ok(out.into_vec())
}

/// 段内局部串池的写入序去重（`ErbcStringTable.intern:733`）。
fn intern(table: &mut Vec<String>, index: &mut HashMap<String, u32>, s: &str) -> u32 {
    if let Some(i) = index.get(s) {
        return *i;
    }
    let i = table.len() as u32;
    table.push(s.to_string());
    index.insert(s.to_string(), i);
    i
}

fn encode_code(code: &[Inst]) -> Vec<u8> {
    let mut out = Out::new();
    out.u32(code.len() as u32);
    for inst in code {
        out.u32(inst.op as u32);
        out.u32(inst.a as u32);
        out.u32(inst.b as u32);
        out.u32(inst.c as u32);
    }
    out.into_vec()
}

fn encode_lines(lines: &[i32]) -> Vec<u8> {
    let mut out = Out::new();
    out.u32(0); // fileTableCount：v1 恒 0
    out.u32(lines.len() as u32);
    for l in lines {
        out.i32(*l);
    }
    out.into_vec()
}

fn encode_call_args(sites: &[CallSite<'_>]) -> Option<Vec<u8>> {
    if sites.is_empty() {
        return None;
    }
    let mut table: Vec<String> = Vec::new();
    let mut index: HashMap<String, u32> = HashMap::new();
    let mut total = 0usize;
    let mut recs = Out::new();
    let mut sorted: Vec<&CallSite> = sites.iter().collect();
    sorted.sort_by_key(|s| s.pc);
    for site in sorted {
        let mut args: Vec<&CallArg> = site.args.iter().collect();
        args.sort_by_key(|a| a.position);
        recs.u32(site.pc);
        recs.u32(args.len() as u32);
        for a in args {
            recs.u32(a.position);
            recs.u32(a.bucket);
            recs.u8(a.flags());
            match &a.name {
                None => recs.u32(NONE as u32),
                Some(n) => {
                    let key = n.as_ref();
                    let i = match index.get(key) {
                        Some(i) => *i,
                        None => {
                            let i = table.len() as u32;
                            table.push(key.to_string());
                            index.insert(key.to_string(), i);
                            i
                        }
                    };
                    recs.u32(i);
                }
            }
        }
        total += site.args.len();
    }
    let mut pool = Out::new();
    write_string_table(&mut pool, &table);
    let mut out = Out::new();
    out.u32(sites.len() as u32);
    out.u32(total as u32);
    out.extend(pool.as_slice());
    out.extend(recs.as_slice());
    Some(out.into_vec())
}

fn encode_param_names(functions: &[FuncInfo<'_>]) -> Option<Vec<u8>> {
    if functions.iter().all(|f| f.param_names.is_empty()) {
        return None;
    }
    let mut table: Vec<String> = Vec::new();
    let mut index: HashMap<String, u32> = HashMap::new();
    let mut recs = Out::new();
    for f in functions {
        recs.u32(f.param_names.len() as u32);
        for n in &f.param_names {
            let key = n.as_ref();
            let i = match index.get(key) {
                Some(i) => *i,
                None => {
                    let i = table.len() as u32;
                    table.push(key.to_string());
                    index.insert(key.to_string(), i);
                    i
                }
            };
            recs.u32(i);
        }
    }
    let mut pool = Out::new();
    write_string_table(&mut pool, &table);
    let mut out = Out::new();
    out.u32(functions.len() as u32);
    out.extend(pool.as_slice());
    out.extend(recs.as_slice());
    Some(out.into_vec())
}

/// `STRING_TABLE ::= u32 count | u32 dataLen | u32 offset[count+1] | data[dataLen]`
/// （`ErbcFormat.kt:718-756`，UTF-8）。泛型项：owned `String`（构建侧池）与
/// `Cow<'_, str>`（解码侧借用池）都按 `AsRef<str>` 写出，字节一致。
fn write_string_table<S: AsRef<str>>(out: &mut Out, items: &[S]) {
    // PERF-15：两遍扫（先算总长再写），不建中间 `Vec<Vec<u8>>` —— 段 3 池 2,130,435 项
    // 时旧版要 213 万次小 Vec 分配 + 一次全量二次拷贝（实测 0.9 s），两遍扫只多一次
    // `len()` 求和，字节序完全不变。
    out.u32(items.len() as u32);
    let total: usize = items.iter().map(|s| s.as_ref().len()).sum();
    out.u32(total as u32);
    let mut off = 0usize;
    for s in items {
        out.u32(off as u32);
        off += s.as_ref().len();
    }
    out.u32(off as u32);
    out.reserve(total);
    for s in items {
        out.extend(s.as_ref().as_bytes());
    }
}

// ---------------------------------------------------------------------------
// 段解码
// ---------------------------------------------------------------------------

fn read_string_pool<'a>(body: &'a [u8]) -> Result<Vec<&'a str>, String> {
    let mut c = Cur::new(body);
    let items = read_string_table(&mut c)?;
    if !c.rest().is_empty() {
        return Err(format!("段 0 尾部多出 {} 字节", c.rest().len()));
    }
    Ok(items)
}

/// PERF-05：返回 `&'a str` 视图 —— 偏移校验后直接切 `data` 区，**不做 `to_string`**。
/// 借用态被上层包成 `Cow::Borrowed`（段 0 主池）或直接落进 `FuncInfo`/`CallArg`（段 4/7/8）；
/// 段 2/3 的局部池因 `ExprNode` 保持 owned 而在各自读侧 `to_string`。
fn read_string_table<'a>(c: &mut Cur<'a>) -> Result<Vec<&'a str>, String> {
    let count = c.u32()? as usize;
    let data_len = c.u32()? as usize;
    let mut offsets = Vec::with_capacity(count + 1);
    for _ in 0..=count {
        offsets.push(c.u32()? as usize);
    }
    let data = c.take(data_len)?;
    let mut prev = 0usize;
    for i in 0..=count {
        if i > 0 && offsets[i] < prev {
            return Err(format!("字符串表第 {i} 项偏移 {} 少于前一项 {prev}", offsets[i]));
        }
        if offsets[i] > data_len {
            return Err(format!("字符串表第 {i} 项偏移 {} 越过数据长度 {data_len}", offsets[i]));
        }
        prev = offsets[i];
    }
    if offsets[count] != data_len {
        return Err(format!(
            "字符串表末位偏移 {} ≠ 数据长度 {data_len}",
            offsets[count]
        ));
    }
    let mut out = Vec::with_capacity(count);
    for i in 0..count {
        let s = std::str::from_utf8(&data[offsets[i]..offsets[i + 1]])
            .map_err(|_| format!("字符串表第 {i} 项不是合法 UTF-8"))?;
        out.push(s);
    }
    Ok(out)
}

fn read_constants(body: &[u8]) -> Result<Vec<i64>, String> {
    let mut c = Cur::new(body);
    let count = c.u32()? as usize;
    let doubles = c.u32()? as usize;
    if doubles != 0 {
        return Err(format!("段 1 的 doubleCount={doubles}（v1 恒 0）"));
    }
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(c.i64()?);
    }
    if !c.rest().is_empty() {
        return Err(format!("段 1 尾部多出 {} 字节", c.rest().len()));
    }
    Ok(out)
}

fn read_functions<'a>(body: &'a [u8]) -> Result<(Vec<FuncInfo<'a>>, u32, u32), String> {
    let mut c = Cur::new(body);
    let count = c.u32()? as usize;
    let entry = c.u32()?;
    let global_slots = c.u32()?;
    let pool = read_string_table(&mut c)?;
    let mut out = Vec::with_capacity(count);
    for i in 0..count {
        let name_idx = c.u32()? as usize;
        let entry_pc = c.i32()?;
        let arity = c.i32()?;
        let slot_count = c.i32()?;
        let flags = c.u32()?;
        if flags != 0 {
            return Err(format!("段 4 第 {i} 条函数标志 {flags} ≠ 0（v1 恒 0）"));
        }
        let label_count = c.u32()? as usize;
        let mut labels = Vec::with_capacity(label_count);
        for _ in 0..label_count {
            let n = c.u32()? as usize;
            let pc = c.i32()?;
            let name = pool
                .get(n)
                .ok_or_else(|| format!("段 4 第 {i} 个函数的标签名下标 {n} 越界"))?;
            labels.push((Cow::Borrowed(*name), pc));
        }
        let name = pool
            .get(name_idx)
            .ok_or_else(|| format!("段 4 第 {i} 个函数名下标 {name_idx} 越界"))?;
        out.push(FuncInfo {
            name: Cow::Borrowed(name),
            entry_pc,
            arity,
            slot_count,
            labels,
            param_names: Vec::new(),
        });
    }
    if !c.rest().is_empty() {
        return Err(format!("段 4 记录区尾部多出 {} 字节", c.rest().len()));
    }
    Ok((out, entry, global_slots))
}

fn read_code(body: &[u8]) -> Result<Vec<Inst>, String> {
    let mut c = Cur::new(body);
    let count = c.u32()? as usize;
    let words = count
        .checked_mul(WORDS)
        .ok_or_else(|| format!("段 5 条数 {count} × {WORDS} 溢出"))?;
    if body.len() != 4 + words * 4 {
        return Err(format!("段 5 长度 {} ≠ 4 + {count}×16", body.len()));
    }
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(Inst::new(
            c.u32()? as i32,
            c.u32()? as i32,
            c.u32()? as i32,
            c.u32()? as i32,
        ));
    }
    Ok(out)
}

fn read_lines(body: &[u8]) -> Result<Vec<i32>, String> {
    let mut c = Cur::new(body);
    let file_table = c.u32()?;
    let count = c.u32()? as usize;
    if file_table != 0 {
        return Err(format!("段 6 的 fileTableCount={file_table}（v1 恒 0）"));
    }
    if body.len() != 8 + count * 4 {
        return Err(format!("段 6 长度 {} ≠ 8 + {count}×4", body.len()));
    }
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        out.push(c.i32()?);
    }
    Ok(out)
}

fn read_call_args<'a>(body: &'a [u8]) -> Result<Vec<CallSite<'a>>, String> {
    let mut c = Cur::new(body);
    let sites = c.u32()? as usize;
    let total_args = c.u32()? as usize;
    let pool = read_string_table(&mut c)?;
    let mut out = Vec::with_capacity(sites);
    let mut seen = 0usize;
    for i in 0..sites {
        let pc = c.u32()?;
        let n = c.u32()? as usize;
        let mut args = Vec::with_capacity(n);
        for _ in 0..n {
            let position = c.u32()?;
            let bucket = c.u32()?;
            let flags = c.take(1)?[0];
            let name_idx = c.u32()? as i32;
            let name = if name_idx == NONE {
                None
            } else {
                Some(Cow::Borrowed(
                    pool.get(name_idx as usize)
                        .copied()
                        .ok_or_else(|| {
                            format!("段 7 第 {i} 个站点的实参名下标 {name_idx} 越界")
                        })?,
                ))
            };
            args.push(CallArg::from_flags(position, bucket, flags, name)?);
        }
        if let Some(prev) = out.last() {
            let prev: &CallSite = prev;
            if prev.pc >= pc {
                return Err(format!("段 7 站点 pc 未严格升序（第 {i} 条 {pc}）"));
            }
        }
        seen += n;
        out.push(CallSite { pc, args });
    }
    if !c.rest().is_empty() {
        return Err(format!("段 7 记录区尾部多出 {} 字节", c.rest().len()));
    }
    if seen != total_args {
        return Err(format!("段 7 实参总数对不上：声明 {total_args}，实际 {seen}"));
    }
    Ok(out)
}

fn read_param_names<'a>(body: &'a [u8]) -> Result<Vec<Vec<Cow<'a, str>>>, String> {
    let mut c = Cur::new(body);
    let func_count = c.u32()? as usize;
    let pool = read_string_table(&mut c)?;
    let mut out = Vec::with_capacity(func_count);
    for i in 0..func_count {
        let n = c.u32()? as usize;
        let mut names = Vec::with_capacity(n);
        for _ in 0..n {
            let idx = c.u32()? as usize;
            names.push(Cow::Borrowed(
                pool.get(idx)
                    .copied()
                    .ok_or_else(|| format!("段 8 第 {i} 个函数的形参名下标 {idx} 越界"))?,
            ));
        }
        out.push(names);
    }
    if !c.rest().is_empty() {
        return Err(format!("段 8 记录区尾部多出 {} 字节", c.rest().len()));
    }
    Ok(out)
}

// ---------------------------------------------------------------------------
// 读写小工具（本模块自持，避免把 `rewrite` 的私有游标公开）
// ---------------------------------------------------------------------------

struct Cur<'a> {
    b: &'a [u8],
    at: usize,
}

impl<'a> Cur<'a> {
    fn new(b: &'a [u8]) -> Self {
        Self { b, at: 0 }
    }

    fn u32(&mut self) -> Result<u32, String> {
        let end = self.at + 4;
        if end > self.b.len() {
            return Err(format!("段正文读到 {end} 越界（长度 {}）", self.b.len()));
        }
        let v = u32::from_le_bytes(self.b[self.at..end].try_into().unwrap());
        self.at = end;
        Ok(v)
    }

    fn u8(&mut self) -> Result<u8, String> {
        if self.at >= self.b.len() {
            return Err(format!("段正文读到 {} 越界（长度 {}）", self.at, self.b.len()));
        }
        let v = self.b[self.at];
        self.at += 1;
        Ok(v)
    }

    fn u16(&mut self) -> Result<u16, String> {
        let end = self.at + 2;
        if end > self.b.len() {
            return Err(format!("段正文读到 {end} 越界（长度 {}）", self.b.len()));
        }
        let v = u16::from_le_bytes(self.b[self.at..end].try_into().unwrap());
        self.at = end;
        Ok(v)
    }

    fn i32(&mut self) -> Result<i32, String> {
        Ok(self.u32()? as i32)
    }

    fn i64(&mut self) -> Result<i64, String> {
        let end = self.at + 8;
        if end > self.b.len() {
            return Err(format!("段正文读到 {end} 越界（长度 {}）", self.b.len()));
        }
        let v = i64::from_le_bytes(self.b[self.at..end].try_into().unwrap());
        self.at = end;
        Ok(v)
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], String> {
        let end = self.at + n;
        if end > self.b.len() {
            return Err(format!(
                "段正文要 {n} 字节但只剩 {}",
                self.b.len().saturating_sub(self.at)
            ));
        }
        let s = &self.b[self.at..end];
        self.at = end;
        Ok(s)
    }

    fn rest(&self) -> &'a [u8] {
        &self.b[self.at..]
    }
}

struct Out {
    v: Vec<u8>,
}

impl Out {
    fn new() -> Self {
        Self { v: Vec::new() }
    }

    /// 预置容量：段长可估时先要到，省掉增长期的 realloc + 拷贝（PERF-15）。
    fn with_capacity(n: usize) -> Self {
        Self {
            v: Vec::with_capacity(n),
        }
    }

    fn reserve(&mut self, n: usize) {
        self.v.reserve(n);
    }

    fn len(&self) -> usize {
        self.v.len()
    }

    fn as_slice(&self) -> &[u8] {
        &self.v
    }

    fn u8(&mut self, x: u8) {
        self.v.push(x);
    }

    fn u16(&mut self, x: u16) {
        self.v.extend_from_slice(&x.to_le_bytes());
    }

    fn u32(&mut self, x: u32) {
        self.v.extend_from_slice(&x.to_le_bytes());
    }

    fn i32(&mut self, x: i32) {
        self.v.extend_from_slice(&x.to_le_bytes());
    }

    fn i64(&mut self, x: i64) {
        self.v.extend_from_slice(&x.to_le_bytes());
    }

    fn extend(&mut self, s: &[u8]) {
        self.v.extend_from_slice(s);
    }

    fn into_vec(self) -> Vec<u8> {
        self.v
    }
}

// ---------------------------------------------------------------------------
// 单测：构建器语义 + 模型 ↔ 字节往返
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    /// 反证用例：语句指令的语句池下标越界 / 空池却带语句指令，validate 必须当场拒并点名下标与池长度，
    /// 不裸下标访问（越界引用落到消费点就是 panic）。
    #[test]
    fn stmt_refs_reject_out_of_range_marker_index() {
        // 坏输入：语句指令 op=39（IF，落在 29..197），a=99 越界，池共 1 条。
        let bad = Inst::new(39, 99, 0, 0);
        let pool = Some(StmtPool {
            strings: vec![],
            nodes: vec![],
            stmts: vec![Stmt::default()],
        });
        let err = validate_stmt_refs(&[bad], pool.as_ref()).unwrap_err();
        assert!(err.contains("99"), "错误须点名越界下标: {err}");
        assert!(err.contains("1"), "错误须点名池长度: {err}");

        // 空语句池却出现语句指令同样拒。
        assert!(validate_stmt_refs(&[bad], None).is_err());

        // 合法下标通过；内部指令（0..28 / 198+）的 a 不参与本闸校验。
        let ok = Inst::new(39, 0, 0, 0);
        validate_stmt_refs(&[ok], pool.as_ref()).unwrap();
        let internal = Inst::new(23, 5, 0, 0); // _RET 内部指令
        validate_stmt_refs(&[internal], None).unwrap();
    }

    /// 一个最小 v2 程序：一条 _RET、一条 _CALL（函数表两项）、一个调用点实参表、
    /// 一个带 `$标签` 的函数、一条行号表 —— 覆盖七个类型化段的全部字段。
    fn sample_program() -> Program<'static> {
        let mut b = CodeBuilder::new();
        let ret = b.emit(0, NONE, 0, 0, -1);
        assert_eq!(ret, 0);
        let call_pc = b.emit(1, 0, 0, NONE, 12);
        // 回填 _CALL 的函数下标
        b.patch(call_pc, 1, 1).unwrap();
        let arity_slot = b.constant(7);
        let str_slot = b.string("MAIN");
        assert_eq!(b.string("MAIN"), str_slot, "串池必须按值去重");
        assert_eq!(b.constant(7), arity_slot, "常量池必须按值去重");
        let f0 = b
            .declare_function("MAIN", 0, 2, 3, vec!["A".to_string(), "B".to_string()])
            .unwrap();
        let f1 = b.declare_function("@SUB", 1, 0, 1, Vec::new()).unwrap();
        assert_eq!((f0, f1), (0, 1));
        let l0 = b.declare_label(f0, "$loop", 2).unwrap();
        assert_eq!(l0, 0);
        // 同名幂等：第二次登记只更新 pc，不新增条目
        let l0b = b.declare_label(f0, "$LOOP", 1).unwrap();
        assert_eq!((l0, l0b), (0, 0));
        assert_eq!(b.label_index(f0, "$loop"), 0);
        assert_eq!(b.label_index(f0, "$missing"), -1);
        b.set_function_slots(f0, 4).unwrap();
        assert_eq!(b.function_index("MAIN"), 0);
        assert_eq!(b.function_index("@SUB"), 1);
        assert_eq!(b.function_index("@NOPE"), -1);
        b.declare_call_args(
            call_pc as u32,
            vec![
                CallArg {
                    position: 1,
                    bucket: 1,
                    is_str: false,
                    present: true,
                    is_float: false,
                    name: Some(Cow::Owned("X".to_string())),
                },
                CallArg {
                    position: 0,
                    bucket: 0,
                    is_str: true,
                    present: true,
                    is_float: false,
                    name: None,
                },
            ],
        );
        let _ = str_slot;
        b.build(0).unwrap()
    }

    #[test]
    fn builder_emit_patch_and_lines() {
        let p = sample_program();
        assert_eq!(p.code.len(), 2);
        assert_eq!(p.code[1].a, 1, "patch 要落到 _CALL 的 a 槽");
        assert_eq!(p.lines.as_ref().unwrap(), &vec![-1, 12]);
        assert_eq!(p.functions[0].slot_count, 4, "set_function_slots 只抬不降");
        assert_eq!(p.functions[0].labels, vec![("$LOOP".into(), 1)]);
        assert_eq!(p.version, 2);
    }

    #[test]
    fn builder_rejects_arity_over_slots() {
        let mut b = CodeBuilder::new();
        b.emit(0, NONE, 0, 0, -1);
        b.declare_function("F", 0, 5, 2, Vec::new()).unwrap();
        let err = b.build(0).unwrap_err();
        assert!(err.contains("arity(5) 大于 slotCount(2)"), "实得: {err}");
    }

    #[test]
    fn builder_rejects_duplicate_function() {
        let mut b = CodeBuilder::new();
        b.emit(0, NONE, 0, 0, -1);
        b.declare_function("F", 0, 0, 0, Vec::new()).unwrap();
        assert!(b.declare_function("F", 0, 0, 0, Vec::new()).is_err());
    }

    #[test]
    fn builder_rejects_bad_global_slot() {
        let mut b = CodeBuilder::new();
        assert!(b.note_global_slot(5).is_ok());
        assert_eq!(b.global_slots, 6);
        assert!(b.note_global_slot(-1).is_err());
        assert!(b.note_global_slot(i32::MAX).is_err(), "0x7FFFFFFF 编码后等于 NONE 哨兵");
    }

    #[test]
    fn model_roundtrips_through_bytes() {
        let p = sample_program();
        let bytes = p.encode().unwrap();
        let back = decode(&bytes).unwrap();
        assert_eq!(back, p, "结构 → 字节 → 结构 必须逐字段相同");
        let again = back.encode().unwrap();
        assert_eq!(again, bytes, "第二次编码必须逐字节相同");
    }

    /// 段 3：按身份追加（同字段两条也各占一条）、串池/节点区往返、二次编码字节相等。
    #[test]
    fn stmt_pool_roundtrips_and_never_dedupes() {
        let mut b = CodeBuilder::new();
        b.emit(0, NONE, 0, 0, -1);
        b.declare_function("F", 0, 0, 0, Vec::new()).unwrap();
        b.seed_stmt_string("LET");

        let node = b.intern_stmt_node(ExprNode::IntLiteral {
            value: 5,
            line: 1,
            col: 2,
        });
        let st = Stmt {
            tag: 23,
            line: 7,
            raw: 11,
            code: 0,
            body: StmtBody::One(3),
            arg: Some(Arg {
                tag: 2,
                is_const: true,
                konst: Some((0, 9)),
                body: ArgBody::One(node),
            }),
        };
        assert_eq!(b.add_statement(st.clone()), 0);
        assert_eq!(
            b.add_statement(st.clone()),
            1,
            "字段完全相同的两条语句也必须各占一条（Program.addStatement:818 只追加、无 memo）"
        );

        let p = b.build(0).unwrap();
        let pool = p.stmts.as_ref().unwrap();
        assert_eq!(pool.stmts.len(), 2);
        assert_eq!(pool.nodes.len(), 1);
        assert_eq!(pool.strings, vec!["LET".to_string()]);

        let bytes = p.encode().unwrap();
        let back = decode(&bytes).unwrap();
        assert_eq!(back, p, "段 3 必须逐字段往返");
        assert_eq!(back.encode().unwrap(), bytes);
    }

    /// 段 3：37 个语句标签与 47 个参数标签的**每个形状**至少走一遍往返。
    #[test]
    fn stmt_pool_covers_every_shape() {
        let case = CaseItem {
            kind: 2,
            left: 3,
            right: 4,
            op: 5,
        };
        let mk = |i: u8, tag: u8, body: StmtBody, arg_tag: u8, arg: ArgBody| Stmt {
            tag,
            line: i as i32,
            raw: i as u32 * 2,
            code: 0,
            body,
            arg: Some(Arg {
                tag: arg_tag,
                is_const: i % 2 == 0,
                konst: if i % 2 == 0 { Some((0, i as i64)) } else { None },
                body: arg,
            }),
        };
        let stmts = vec![
            mk(0, 1, StmtBody::NoFields, 1, ArgBody::Void),
            mk(1, 2, StmtBody::Print { arg_type: 4, bits: 0x0102, flag: -3 }, 2, ArgBody::One(7)),
            mk(2, 4, StmtBody::Assign { dest: 1, op: 2 }, 3, ArgBody::ExprList(vec![1, 2, 3])),
            mk(3, 11, StmtBody::If { cond: 3, single: 1 }, 4, ArgBody::Types(vec![(1, 5), (2, 6)])),
            mk(
                4,
                16,
                StmtBody::Case(vec![case]),
                5,
                ArgBody::VarArray { name: 8, array: vec![1, -2], tail: 9 },
            ),
            mk(5, 32, StmtBody::Returns(vec![1, u32::MAX]), 7, ArgBody::Bit { dest: 1, exprs: vec![2, 3] }),
            mk(6, 33, StmtBody::One(u32::MAX), 8, ArgBody::Cases(vec![case, case])),
            mk(
                7,
                5,
                StmtBody::One(9),
                11,
                ArgBody::Ref { ref_name: 1, src_name: 2, src_term: 3, by_name: 1 },
            ),
            mk(8, 9, StmtBody::One(9), 15, ArgBody::ArraySort { dest: 1, sort: 2, a: 3, b: 4 }),
            mk(9, 6, StmtBody::One(9), 19, ArgBody::Call { name: 1, args: vec![2], params: vec![3, 4] }),
            mk(
                10,
                12,
                StmtBody::One(9),
                24,
                ArgBody::DtColumn { dt: 1, column: 2, cols: vec![1, 0], exprs: vec![3] },
            ),
            mk(
                11,
                15,
                StmtBody::One(9),
                31,
                ArgBody::PrintImg { name: 1, nameb: 2, namem: 3, parts: None },
            ),
            mk(
                12,
                26,
                StmtBody::One(9),
                31,
                ArgBody::PrintImg {
                    name: 1,
                    nameb: 2,
                    namem: 3,
                    parts: Some(vec![(4, 1), (5, 0)]),
                },
            ),
            mk(13, 23, StmtBody::One(9), 32, ArgBody::Shape(vec![(1, 1), (2, 0)])),
            mk(14, 37, StmtBody::One(9), 35, ArgBody::SaveVar { term: 1, sav_mes: 2, strings: vec![3] }),
            mk(15, 3, StmtBody::NoFields, 36, ArgBody::Set { dest: 1, term: 2, add_const: 1 }),
            mk(
                16,
                10,
                StmtBody::NoFields,
                37,
                ArgBody::SetArray { dest: 1, exprs: vec![2], ints: Some(vec![3, 4]), strs: None },
            ),
            mk(
                17,
                13,
                StmtBody::NoFields,
                37,
                ArgBody::SetArray { dest: 1, exprs: vec![], ints: None, strs: Some(vec![5]) },
            ),
            mk(18, 14, StmtBody::NoFields, 38, ArgBody::SortChara { key: 7, order: 2 }),
            mk(19, 17, StmtBody::NoFields, 43, ArgBody::Times { dest: 1, value: 0x3ff0_0000_0000_0000 }),
            mk(20, 18, StmtBody::NoFields, 46, ArgBody::Times { dest: 1, value: 0 }),
            mk(21, 19, StmtBody::NoFields, 47, ArgBody::HtmlLineEnd { term: 1, line_end: 2 }),
            mk(22, 20, StmtBody::NoFields, 17, ArgBody::U32x2([1, 2])),
            mk(23, 21, StmtBody::NoFields, 13, ArgBody::U32x3([1, 2, 3])),
            mk(24, 22, StmtBody::NoFields, 22, ArgBody::U32x4([1, 2, 3, 4])),
            mk(25, 24, StmtBody::NoFields, 14, ArgBody::U32x5([1, 2, 3, 4, 5])),
            mk(26, 25, StmtBody::NoFields, 42, ArgBody::U32x6([1, 2, 3, 4, 5, 6])),
            mk(27, 27, StmtBody::NoFields, 0, ArgBody::Void),
            mk(28, 28, StmtBody::NoFields, 9, ArgBody::One(0)),
        ];
        // 34/35/36 三类自带 ArgTag.NONE（`arg = None`）
        let mut stmts = stmts;
        stmts.push(Stmt {
            tag: 34,
            line: 40,
            raw: 80,
            code: 0,
            body: StmtBody::FuncLabel {
                name: 1,
                strings: vec![2, 3],
                none: 0,
            },
            arg: None,
        });
        stmts.push(Stmt {
            tag: 35,
            line: 41,
            raw: 82,
            code: 0,
            body: StmtBody::GotoLabel { name: 4, none: 0 },
            arg: None,
        });
        stmts.push(Stmt {
            tag: 36,
            line: 42,
            raw: 84,
            code: 0,
            body: StmtBody::Sharp {
                keyword: 5,
                values: vec![1, -1],
                name: 6,
                is_string: 1,
                none: 0,
            },
            arg: None,
        });

        let pool = StmtPool {
            strings: vec!["A".to_string(), "B".to_string()],
            nodes: vec![],
            stmts,
        };
        pool.validate().unwrap();
        let bytes = encode_stmt_pool(&pool).unwrap();
        let back = read_stmt_pool(&bytes).unwrap();
        assert_eq!(back, pool, "段 3 全形状往返必须逐字段相同");
        assert_eq!(encode_stmt_pool(&back).unwrap(), bytes);
        assert_eq!(back.strings, vec!["A".to_string(), "B".to_string()]);
    }

    /// 段 3：未知语句标签 / 未知参数标签 / header 保留位 / isConst 无载荷，一律在读侧当场拒。
    #[test]
    fn stmt_pool_rejects_malformed_records() {
        let bad_tag = StmtPool {
            strings: vec![],
            nodes: vec![],
            stmts: vec![Stmt {
                tag: 99,
                line: 0,
                raw: 0,
                code: 0,
                body: StmtBody::NoFields,
                arg: None,
            }],
        };
        assert!(bad_tag.validate().unwrap_err().contains("99"));

        // 直接拼一段「标签 23、参数 tag=48」的正文：语句数 1、节点数 0、空串池
        let mut body: Vec<u8> = Vec::new();
        body.extend(0u32.to_le_bytes());
        body.extend(1u32.to_le_bytes());
        // 空串池 = count 0 / dataLen 0 / 一个 offsets 项（`ErbcFormat.kt:718-756`）
        body.extend(0u32.to_le_bytes());
        body.extend(0u32.to_le_bytes());
        body.extend(0u32.to_le_bytes());
        body.push(23);
        body.extend(7i32.to_le_bytes());
        body.extend(11u32.to_le_bytes());
        body.extend(0u32.to_le_bytes());
        body.extend(3u32.to_le_bytes()); // One(3)
        body.push(48); // 未知参数标签
        let err = read_stmt_pool(&body).unwrap_err();
        assert!(err.contains("48"), "{err}");

        // header 保留位（bit7）当场拒
        let mut body2: Vec<u8> = Vec::new();
        body2.extend(0u32.to_le_bytes());
        body2.extend(1u32.to_le_bytes());
        body2.extend(0u32.to_le_bytes());
        body2.extend(0u32.to_le_bytes());
        body2.extend(0u32.to_le_bytes());
        body2.push(23);
        body2.extend(7i32.to_le_bytes());
        body2.extend(11u32.to_le_bytes());
        body2.extend(0u32.to_le_bytes());
        body2.extend(3u32.to_le_bytes());
        body2.push(2); // EXPRESSION
        body2.push(0x80); // 保留位
        body2.extend(0u32.to_le_bytes());
        let err2 = read_stmt_pool(&body2).unwrap_err();
        assert!(err2.contains("保留位"), "{err2}");
    }

    /// 段 3：节点子引用越界 / 记录区尾截断，必须在**装载期**拒（与段 2 对称），
    /// 不能等到编码期才被 `StmtPool::validate()` 拦下。
    #[test]
    fn stmt_pool_rejects_bad_child_ref_at_load() {
        // 节点数 1、语句数 0、串池一条 "X"；Unary 节点 operand=999（越界，且 ≥ 自身下标 0）。
        let mut body: Vec<u8> = Vec::new();
        body.extend(1u32.to_le_bytes()); // node_count
        body.extend(0u32.to_le_bytes()); // stmt_count
        body.extend(1u32.to_le_bytes()); // 串条数
        body.extend(1u32.to_le_bytes()); // 数据长度
        body.extend(0u32.to_le_bytes()); // 偏移 0
        body.extend(1u32.to_le_bytes()); // 偏移 1
        body.push(b'X');
        body.push(7); // Unary
        body.extend(0u32.to_le_bytes()); // op 串下标 0
        body.extend(999u32.to_le_bytes()); // operand 越界子引用
        body.extend(0i32.to_le_bytes()); // line
        body.extend(0i32.to_le_bytes()); // col
        let err = read_stmt_pool(&body).unwrap_err();
        assert!(err.contains("999"), "{err}");

        // 尾截断：节点数 1，但正文在节点记录区之前就结束 → 装载期 EOF 拒。
        let mut truncated: Vec<u8> = Vec::new();
        truncated.extend(1u32.to_le_bytes()); // node_count
        truncated.extend(0u32.to_le_bytes()); // stmt_count
        truncated.extend(0u32.to_le_bytes()); // 串条数
        truncated.extend(0u32.to_le_bytes()); // 数据长度
        truncated.extend(0u32.to_le_bytes()); // 偏移
        let err2 = read_stmt_pool(&truncated).unwrap_err();
        assert!(err2.contains("越界") || err2.contains("段正文"), "{err2}");
    }

    /// 段 2：结构去重、根复用、含 FORM 串（三型转换）在内的往返。
    #[test]
    fn expr_pool_roundtrips_and_dedupes() {
        let mut b = CodeBuilder::new();
        b.emit(0, NONE, 0, 0, -1);
        b.declare_function("F", 0, 0, 0, Vec::new()).unwrap();

        let one = b.intern_expr(ExprNode::IntLiteral { value: 1, line: 1, col: 2 });
        // 同一结构再来一次必须拿到同一个节点下标
        let one_again = b.intern_expr(ExprNode::IntLiteral { value: 1, line: 1, col: 2 });
        assert_eq!(one, one_again, "结构相等的节点必须共享");
        let var = b.intern_expr(ExprNode::VarRef {
            name: "X".to_string(),
            sub_key: None,
            operand_type: 1,
            is_no_arg: false,
            is_const: false,
            indices: vec![one],
            line: 1,
            col: 2,
        });
        let call = b.intern_expr(ExprNode::FuncCall {
            name: "GETTIME".to_string(),
            operand_type: 1,
            args: vec![var, NONE as u32],
            line: 3,
            col: 4,
        });
        let text = b.intern_expr(ExprNode::FormString {
            parts: vec![
                FormPart::Text("\\@".to_string()),
                FormPart::Embedded {
                    ast: var,
                    conv: FormConv::YenAt { if_true: call, if_false: one },
                },
                FormPart::Embedded {
                    ast: call,
                    conv: FormConv::Curly { width: Some(one), align_left: true },
                },
            ],
            line: 5,
            col: 1,
        });
        let r0 = b.expr_root(call);
        let r1 = b.expr_root(text);
        // 同一个节点当根再来一次：结构相等 ⇒ 复用同一条目
        assert_eq!(b.expr_root(call), r0);
        assert_eq!((r0, r1), (0, 1));

        let p = b.build(0).unwrap();
        let pool = p.exprs.as_ref().unwrap();
        assert_eq!(pool.roots, vec![call, text]);
        assert_eq!(pool.nodes.len(), 4, "四个不同结构，等于四次 intern");

        let bytes = p.encode().unwrap();
        let back = decode(&bytes).unwrap();
        assert_eq!(back, p, "表达式池必须逐字段往返");
        assert_eq!(back.encode().unwrap(), bytes);
    }

    #[test]
    fn expr_pool_rejects_forward_child_ref() {
        let pool = ExprPool {
            strings: vec!["MINUS".to_string()],
            nodes: vec![ExprNode::Unary { op: "MINUS".to_string(), operand: 1, line: 0, col: 0 }],
            roots: vec![0],
        };
        assert!(pool.validate().is_err(), "子节点下标必须小于父节点下标");
    }

    #[test]
    fn v1_rejects_v2_sections() {
        let mut p = sample_program();
        p.version = 1;
        assert!(p.encode().is_err(), "v1 不许带段 7/8");
    }

    #[test]
    fn callarg_flags_roundtrip() {
        let a = CallArg {
            position: 2,
            bucket: 3,
            is_str: true,
            present: true,
            is_float: true,
            name: None,
        };
        assert_eq!(a.flags(), 0x07);
        let back = CallArg::from_flags(2, 3, a.flags(), None).unwrap();
        assert_eq!(back, a);
        assert!(CallArg::from_flags(2, 3, 0x08, None).is_err());
    }

    #[test]
    fn decode_rejects_truncated_code() {
        let p = sample_program();
        let mut bytes = p.encode().unwrap();
        let n = bytes.len();
        bytes.truncate(n - 1);
        assert!(decode(&bytes).is_err());
    }
}

// ---------------------------------------------------------------------------
// 只读装载面（eratw-vm-ir 的 ProgramImage 用；不改变解码判据，仅暴露段内读取器）
// ---------------------------------------------------------------------------

/// 段 3 头部：`(nodeCount, stmtCount, 局部串池, 串表结束位置)`。
pub(crate) fn stmt_section_head(body: &[u8]) -> Result<(usize, usize, Vec<String>, usize), String> {
    let mut c = Cur::new(body);
    let node_count = c.u32()? as usize;
    let stmt_count = c.u32()? as usize;
    let strings: Vec<String> = read_string_table(&mut c)?
        .into_iter()
        .map(str::to_string)
        .collect();
    Ok((node_count, stmt_count, strings, c.at))
}

/// 逐节点跳过段 3 的节点区，返回记录区起点（v1 侧车无 CRC 时用；完整解析判据同解码）。
pub(crate) fn stmt_skip_nodes_to_records(body: &[u8]) -> Result<usize, String> {
    let mut c = Cur::new(body);
    let node_count = c.u32()? as usize;
    let _stmt_count = c.u32()? as usize;
    let strings: Vec<String> = read_string_table(&mut c)?
        .into_iter()
        .map(str::to_string)
        .collect();
    for i in 0..node_count {
        read_expr_node(&mut c, &strings)
            .map_err(|e| format!("段 3 第 {i}/{node_count} 个节点：{e}"))?;
    }
    Ok(c.at)
}

/// 解一条语句记录（`slice` 恰为该语句字节；尾部有多余字节即报错）。
pub(crate) fn decode_stmt_slice(slice: &[u8], idx: usize) -> Result<Stmt, String> {
    let mut c = Cur::new(slice);
    let st = read_stmt(&mut c, idx)?;
    if !c.rest().is_empty() {
        return Err(format!("第 {idx} 条语句记录尾部多出 {} 字节", c.rest().len()));
    }
    Ok(st)
}

/// 顺序扫描记录区得到每条语句的起始偏移（缺 `.stmt.idx` 侧车时的回退；尾部多余字节即错）。
pub(crate) fn stmt_scan_offsets(records: &[u8], count: usize) -> Result<Vec<u32>, String> {
    let mut c = Cur::new(records);
    let mut out = Vec::with_capacity(count.min(1 << 20));
    for i in 0..count {
        out.push(c.at as u32);
        read_stmt(&mut c, i).map_err(|e| format!("第 {i}/{count} 条语句：{e}"))?;
    }
    if c.at != records.len() {
        return Err(format!(
            "段 3 记录区尾部多出 {} 字节（{count} 条语句解完于 {} / 总长 {}）",
            records.len() - c.at,
            c.at,
            records.len()
        ));
    }
    Ok(out)
}

/// 段 4 函数表（owned 转换在装载面完成）。
pub(crate) fn decode_functions_raw(body: &[u8]) -> Result<(Vec<FuncInfo<'_>>, u32, u32), String> {
    read_functions(body)
}

pub(crate) fn decode_constants_raw(body: &[u8]) -> Result<Vec<i64>, String> {
    read_constants(body)
}

pub(crate) fn decode_code_raw(body: &[u8]) -> Result<Vec<Inst>, String> {
    read_code(body)
}

pub(crate) fn decode_lines_raw(body: &[u8]) -> Result<Vec<i32>, String> {
    read_lines(body)
}

/// 段 7 调用点实参表（借用视图：`CallArg.name` 借自 `body` 的段 7 内嵌串池）。
pub(crate) fn decode_call_args_raw(body: &[u8]) -> Result<Vec<CallSite<'_>>, String> {
    read_call_args(body)
}

/// 段 8 形参名表（逐函数一条 `Vec`；`Cow` 借自 `body` 的段 8 内嵌串池）。
pub(crate) fn decode_param_names_raw(body: &[u8]) -> Result<Vec<Vec<Cow<'_, str>>>, String> {
    read_param_names(body)
}

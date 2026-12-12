//! PERF-12 W1-1a：编译期池分片的**重定位分类表**与「局部下标 → 全局下标」归并平移。
//!
//! 容器格式（v2）一个字都不改：分片只存在于**编译期中间表示**里（每 unit 一份局部池 +
//! 局部下标），归并阶段按 ADR-006 装载序把局部下标翻成全局下标，产出与今天逐字节相同的
//! `erbc.v1` 四件套。见 `docs/agent/CONTRACT-PERF-12-13.md` §0/§2/§3-W1。
//!
//! ## 归并算法 = **逐条目映射**（不是 `+base`）
//!
//! 串 / 常量 / 表达式三池在全局是**按值去重**的（`core/code/Program.kt:692-699` 的
//! `ConstantPool.addString` 走 `getOrPut`）：unit B 的 `"foo"` 若与更早 unit A 的相同，
//! 全局只存 A 那一条，B 的引用必须映射到 **A 的全局下标** —— 该下标可能**小于** B 的 base。
//! 所以 `+base` 会算错。本文件照抄 `Program.adoptSlice`（`Program.kt:2798-2850`）的语义：
//!
//! 1. 按本 unit 的池追加序（`FunctionSlice.poolOps:47-73` 的**有序值列表**，不是长度）
//!    逐条目重放：每个局部值调全局 `getOrPut`（= [`CodeBuilder::string`]），记
//!    `oldIndex → newIndex`，命中则复用旧下标、新条目才追加全局池；
//! 2. 用该映射逐槽改写指令里 `OpcodeRelocation.of(op).at(slot) == STRING` 的槽
//!    （[`relink_string_slots`]）；`NONE` / `FUNCTION` 槽原样、`EXPR_NULLABLE` 的 `-1` 原样；
//!    **查不到映射即抛**（fail-closed，不许留 0 或跳过）。
//!
//! 只有**语句池**是身份追加、严禁去重（`Program.kt:818-822`），那里 `+stmtBase` 才与逐条目
//! 映射等价（1c 范围）。[`shift`] 保留为**模块链接**（`ModuleLinker`）口径的移植面，
//! 不参与本条 lane 的归并。
//!
//! ## 段 2 的段内局部串池**不是**分片对象
//!
//! `ExprPool.strings`（`ir.rs:303-309`）是编码期从表达式树**先序**种入的派生量
//! （`ErbcWriter.kt:632-640`；Rust `ir.rs:1162-1165` 的 `seed_expr_string`），不是指令池
//! 引用面，故不进 unit 中间表示、不参与本条归并（[`LocalStringPool`] 只承载段 0 串池）。
//!
//! ## 单源
//!
//! 分类表的唯一权威是 `core-vm/src/main/kotlin/com/eratw/port/core/code/OpcodeRelocation.kt`
//! （`:12-44` 的 `PoolRef`、`:99-236` 的静态 `TABLE`/`of`）。Kotlin 的 `OpcodeRelocation`
//! 在 `core-vm`，编译器不能直接调，故本文件是**逐槽移植**；终局判据是双腿四件套逐字节
//! 相等（`tests/compile_parity.rs`），不另造跨腿表对拍工具。
//!
//! ## fail-closed 纪律（照 `OpcodeRelocation.kt:84-97`）
//!
//! 表按 `0..=MAX_OPCODE` 稠密建满，**未登记的操作码在首次取表时当场 panic**（含操作码号），
//! 不是留到某条指令执行时静默错值。追加操作码必须同时：末尾追加 TSV 常量、在 [`build_table`]
//! 登记分类、在 `specs/erbc-format.md` §5.6b 补一行。
//!
//! ## 两处历史事故面（本文件的判据来源）
//!
//! * `_RETF.a` 的 [`PoolRef::ExprNullable`] 在 [`NONE_REF`]（-1）时**原样放行、不得平移**
//!   （`OpcodeRelocation.kt:25-31`；`patch/ModuleLinker.kt:534-535`）。4.981 追加 `_RETF` 时
//!   四份判界全漏，零基线模块链接后运行期就地求值 base 段表达式、静默返回别人的值。
//! * [`PoolRef::Function`] 在**模块链接**场景不是机械平移面（`ModuleLinker.kt:541` 直接
//!   `error`）。本 lane 是**单程序 unit 归并**：Rust 侧 `_CALL.a` 全是非负全局下标
//!   （`rustcompile.rs:285-296`：`idx>=0` 才 `cb.patch`），故归并期可以 `+functionBase`，
//!   但必须负值 fail-closed（契约 §2 修正 3）。

use std::sync::OnceLock;

use crate::ir::{Arg, ArgBody, CodeBuilder, ExprArena, Inst, Stmt, StmtBody};

/// 操作码上界（`core/code/OpcodeTable.kt:803,806`：`MAX_OPCODE = _EVAL_FLOAT = 249`）。
pub const MAX_OPCODE: i32 = 249;

/// `ErbcFormat.NONE_REF`（`0xFFFFFFFF` 的 Int 形态）：表达式池「没有这一项」的哨兵。
pub const NONE_REF: i32 = -1;

/// 表条数（= `MAX_OPCODE + 1`，供 schema 闸与单测对拍）。
pub const TABLE_SIZE: usize = (MAX_OPCODE as usize) + 1;

/// 一个操作数槽在**拼接/重定位**时的类别（`OpcodeRelocation.kt:12-44` 的逐项移植）。
///
/// 只回答一个问题：这个槽是不是池下标、是哪个池的下标。槽号、函数内跳转偏移、标签下标、
/// 标志位、维数、增量一律 [`PoolRef::None`] —— 它们在 base 段与续段之间语义不变，拼接时
/// **一个字都不许动**。
#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
pub enum PoolRef {
    /// 非池引用：槽号 / 偏移 / 标签下标 / 标志位 / 立即数。平移与判界都跳过。
    None,
    /// i64 常量池下标。
    Constant,
    /// 驻留字符串池下标。
    String,
    /// 表达式池下标（必存，缺池即拒）。
    Expr,
    /// 表达式池下标，但允许 [`NONE_REF`]（-1）=「没有这一项」。哨兵**不平移**。
    ExprNullable,
    /// 语句池下标（isa 语句 marker 的 a，契约 C3）。
    Statement,
    /// 函数表下标。目前只有 `_CALL.a`；负哨兵 fail-closed（单程序归并口径）。
    Function,
}

impl PoolRef {
    /// 报错文案用的池名（`PoolRef(val poolName)`；[`PoolRef::None`] 不进任何文案分支）。
    pub fn pool_name(self) -> &'static str {
        match self {
            PoolRef::None => "",
            PoolRef::Constant => "常量池",
            PoolRef::String => "字符串池",
            PoolRef::Expr | PoolRef::ExprNullable => "表达式池",
            PoolRef::Statement => "语句池",
            PoolRef::Function => "函数表",
        }
    }
}

/// 一条指令三个操作数槽（a/b/c）的重定位分类（`OperandRelocation.kt:51-64`）。
#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
pub struct OperandRelocation {
    pub a: PoolRef,
    pub b: PoolRef,
    pub c: PoolRef,
}

impl OperandRelocation {
    /// 三槽都不是池引用（绝大多数操作码共用这一份）。
    pub const EMPTY: OperandRelocation = OperandRelocation {
        a: PoolRef::None,
        b: PoolRef::None,
        c: PoolRef::None,
    };

    pub const fn new(a: PoolRef, b: PoolRef, c: PoolRef) -> Self {
        Self { a, b, c }
    }

    /// 按槽号取分类（`OperandRelocation.kt:53-58`）。
    pub fn at(&self, slot: usize) -> Result<PoolRef, String> {
        match slot {
            0 => Ok(self.a),
            1 => Ok(self.b),
            2 => Ok(self.c),
            other => Err(format!("操作数槽号越界: {other}（合法 0..2 = a/b/c）")),
        }
    }

    /// 三槽全 [`PoolRef::None`]（平移与判界可整条跳过）。
    pub fn is_empty(&self) -> bool {
        *self == OperandRelocation::EMPTY
    }
}

static TABLE: OnceLock<[OperandRelocation; TABLE_SIZE]> = OnceLock::new();

/// 分类表（首次访问时建表；未登记即 panic，见模块头「fail-closed 纪律」）。
pub fn table() -> &'static [OperandRelocation; TABLE_SIZE] {
    TABLE.get_or_init(build_table)
}

/// 取一条操作码的三槽分类（`OpcodeRelocation.of:228-233`）。
///
/// 操作码越出 `0..=MAX_OPCODE` ⇒ `Err`（脏字节）；表内空位早在 [`build_table`] 就 panic 过。
pub fn of(op: i32) -> Result<OperandRelocation, String> {
    if !(0..=MAX_OPCODE).contains(&op) {
        return Err(format!(
            "操作码 {op} 越出 0..={MAX_OPCODE}：无重定位分类（字节码损坏）"
        ));
    }
    Ok(table()[op as usize])
}

/// 建表：逐操作码登记，顺序与分组**逐行照抄** `OpcodeRelocation.kt:118-211`，
/// 便于两腿人工对读（Kotlin 的 `put` 只有符号常量名，编号见 `tests/data/opcodes.tsv`）。
fn build_table() -> [OperandRelocation; TABLE_SIZE] {
    let mut t = [OperandRelocation::EMPTY; TABLE_SIZE];
    let mut used = [false; TABLE_SIZE];
    {
        let mut put = |op: i32, a: PoolRef, b: PoolRef, c: PoolRef| {
            let i = op as usize;
            assert!(
                !used[i],
                "操作码 {op} 重复登记重定位分类（只许末尾追加、不得重排）"
            );
            used[i] = true;
            t[i] = OperandRelocation::new(a, b, c);
        };
        let none = PoolRef::None;

        // ---- VM 内部指令 0..28 ----
        put(0, none, none, none); // _NOP
        put(1, none, none, none); // _HALT
        put(2, none, PoolRef::Constant, none); // _SET_INT   b = 常量池
        put(3, none, PoolRef::String, none); // _SET_STR   b = 字符串池
        put(4, none, none, none); // _MOV_INT
        put(5, none, none, none); // _MOV_STR
        put(6, none, none, none); // _ADD
        put(7, none, none, none); // _SUB
        put(8, none, none, none); // _MUL
        put(9, none, none, none); // _DIV
        put(10, none, none, none); // _MOD
        put(11, none, none, none); // _NEG
        put(12, none, none, none); // _EQ
        put(13, none, none, none); // _NE
        put(14, none, none, none); // _LT
        put(15, none, none, none); // _LE
        put(16, none, none, none); // _GT
        put(17, none, none, none); // _GE
        put(18, none, none, none); // _NOT
        put(19, none, none, none); // _JUMP
        put(20, none, none, none); // _JUMP_IF_FALSE
        put(21, none, none, none); // _JUMP_IF_TRUE
        put(22, PoolRef::Function, none, none); // _CALL  a = 函数表
        put(23, none, none, none); // _RET
        put(24, none, none, none); // _PRINT_INT
        put(25, none, none, none); // _PRINT_STR
        put(26, PoolRef::String, none, none); // _PRINT_LITERAL  a = 字符串池
        put(27, PoolRef::Expr, none, none); // _EVAL_INT      a = 表达式池
        put(28, PoolRef::Expr, none, none); // _EVAL_STR      a = 表达式池

        // ---- isa 语句 marker 29..197：a = 语句池，b = 0，c = NONE（契约 C3）----
        for op in 29..=197 {
            put(op, PoolRef::Statement, none, none);
        }

        // ---- 编译器扩展 198..201：名字槽 / 标签下标，都不是池引用 ----
        put(198, none, none, none); // _CALL_BY_NAME
        put(199, none, none, none); // _JUMP_BY_NAME
        put(200, none, none, none); // _JUMP_DYN
        put(201, none, none, none); // _RETS

        // ---- 栈码组 202..243（T2-21）----
        put(202, PoolRef::Constant, none, none); // _STK_PUSH_IMM
        put(203, PoolRef::String, none, none); // _STK_PUSH_STR
        put(204, none, none, none); // _STK_DUP_I
        put(205, none, none, none); // _STK_DROP
        put(206, none, none, none); // _STK_DROP_S
        put(207, PoolRef::String, none, none); // _STK_PUSH_VAR_I
        put(208, PoolRef::String, none, none); // _STK_PUSH_VAR_S
        put(209, PoolRef::String, none, none); // _STK_PLUS_VAR_I
        put(210, PoolRef::String, none, none); // _STK_STORE_VAR_I
        put(211, PoolRef::String, none, none); // _STK_STORE_VAR_S
        put(212, none, none, none); // _STK_ADD
        put(213, none, none, none); // _STK_SUB
        put(214, none, none, none); // _STK_MUL
        put(215, none, none, none); // _STK_DIV
        put(216, none, none, none); // _STK_MOD
        put(217, none, none, none); // _STK_NEG
        put(218, none, none, none); // _STK_BITAND
        put(219, none, none, none); // _STK_BITOR
        put(220, none, none, none); // _STK_BITXOR
        put(221, none, none, none); // _STK_SHL
        put(222, none, none, none); // _STK_SHR
        put(223, none, none, none); // _STK_BITNOT
        put(224, none, none, none); // _STK_EQ
        put(225, none, none, none); // _STK_NE
        put(226, none, none, none); // _STK_LT
        put(227, none, none, none); // _STK_LE
        put(228, none, none, none); // _STK_GT
        put(229, none, none, none); // _STK_GE
        put(230, none, none, none); // _STK_SEQ
        put(231, none, none, none); // _STK_SNE
        put(232, none, none, none); // _STK_SLT
        put(233, none, none, none); // _STK_SLE
        put(234, none, none, none); // _STK_SGT
        put(235, none, none, none); // _STK_SGE
        put(236, none, none, none); // _STK_CONCAT
        put(237, none, none, none); // _STK_SREPEAT
        put(238, none, none, none); // _STK_I2S
        put(239, none, none, none); // _STK_JZ_POP
        put(240, none, none, none); // _STK_JNZ_POP
        put(241, none, none, none); // _STK_JZ_KEEP
        put(242, none, none, none); // _STK_POP_SLOT_I
        put(243, none, none, none); // _STK_POP_SLOT_S

        // ---- 末尾追加段 244..249（编号见 `OpcodeTable.kt:742,785,788,803`）----
        put(244, PoolRef::ExprNullable, none, none); // _RETF          a = 表达式池（可 NONE_REF）
        put(245, none, none, none); // _CALL_STR
        put(246, PoolRef::Expr, none, none); // _EVAL_INT_JZ   a = 表达式池
        put(247, none, none, none); // _LT_JZ
        put(248, none, none, none); // _GT_JZ
        put(249, PoolRef::Expr, none, none); // _EVAL_FLOAT    a = 表达式池
    }
    // fail-closed：空位当场 panic（不是留到运行期静默读错段）。
    for op in 0..=MAX_OPCODE {
        let i = op as usize;
        assert!(
            used[i],
            "操作码 {op} 未登记重定位分类：追加操作码必须在 build_table 与 \
             specs/erbc-format.md §5.6b 同步登记"
        );
    }
    t
}

/// 池引用机械平移：原始操作数必须非负，平移结果不得越 Int 正域
/// （`ModuleLinker.shiftIndex:538-545`）。
fn shift_index(raw: i32, base: i32, what: &str) -> Result<i32, String> {
    if raw < 0 {
        return Err(format!("{what} 引用下标 {raw} 为负——病态产物"));
    }
    let shifted = raw as i64 + base as i64;
    if shifted > i32::MAX as i64 {
        return Err(format!("{what} 平移后越 Int 正域：{raw} + {base} = {shifted}"));
    }
    Ok(shifted as i32)
}

/// 按表分类做机械平移（`ModuleLinker.shiftPoolRef:516-536` 的口径，**模块链接**语义）。
///
/// [`PoolRef::None`] 原样返回：槽号 / 函数内偏移 / 标签下标 / 标志位 / 维数拼接后语义不变，
/// 一个字都不许动。唯一的负值例外是 [`PoolRef::ExprNullable`] 的 [`NONE_REF`]：那是
/// 「没有这一项」的哨兵，**不平移**，否则 `_RETF` 无返回值会变成求值 base 段末条表达式。
///
/// [`PoolRef::Function`]：单程序 unit 归并可以 `+functionBase`，但负哨兵 fail-closed
/// （契约 §2 修正 3；模块链接场景不在本 lane 范围）。
///
/// ## 本函数**不是**池分片的归并算法
///
/// `+base` 只在「后段整块接在前段屁股后面、两段池互不重叠」时成立。`Program.adoptSlice`
/// （`core/code/Program.kt:2798-2850`）证明本条 lane 不满足这个前提：串 / 常量 / 表达式
/// 三池**全局按值去重**（`ConstantPool.addString:692-699` 走 `getOrPut`），本 unit 引用的
/// 值若早被更前面的 unit 引入过，它的全局下标**小于**本 unit 的 base（`+base` 会算错）。
/// 故：
///
/// * 串池归并一律走 [`LocalStringPool::commit`] + [`relink_string_slots`] 的**逐条目映射**
///   （`oldIndex → newIndex`，查不到即拒），1a 已落地；
/// * 1b 接常量 / 表达式池时同样逐条目映射（`adoptSlice` 的 `PoolOp` 重放）；
/// * 只有**语句池**是身份追加、严禁去重（`Program.addStatement:818-822`），那时 `+stmtBase`
///   才与逐条目映射等价。
///
/// 本函数因此只作分类表的可执行口径与单测对象（`ModuleLinker` 的移植面），**不参与**
/// 1a 的归并。
pub fn shift(r: PoolRef, raw: i32, base: i32) -> Result<i32, String> {
    match r {
        PoolRef::None => Ok(raw),
        PoolRef::Constant => shift_index(raw, base, PoolRef::Constant.pool_name()),
        PoolRef::String => shift_index(raw, base, PoolRef::String.pool_name()),
        PoolRef::Expr => shift_index(raw, base, PoolRef::Expr.pool_name()),
        PoolRef::ExprNullable => {
            if raw == NONE_REF {
                // 哨兵原样放行：平移会让 `_RETF` 静默返回别人的值（历史事故面）。
                Ok(raw)
            } else {
                shift_index(raw, base, PoolRef::ExprNullable.pool_name())
            }
        }
        PoolRef::Statement => shift_index(raw, base, PoolRef::Statement.pool_name()),
        PoolRef::Function => {
            if raw < 0 {
                Err(format!(
                    "函数表引用负哨兵 {raw}——单程序 unit 归并只认非负全局下标\
                     （负哨兵属模块链接，走 CallRelocation 语义决议）"
                ))
            } else {
                shift_index(raw, base, PoolRef::Function.pool_name())
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 串池分片（W1-1a 的落地对象）
// ---------------------------------------------------------------------------

/// 单个 unit 的**局部串池**（编译期分片的中间表示）。
///
/// 等价物 = Kotlin `FunctionSlice.poolOps`（`FunctionSlice.kt:47-73`）里 `KIND_STRING` 那一
/// 部分的**有序值列表**（不是长度 —— 只记长度推不出映射）。局部按值去重，与
/// `CodeBuilder::string`（`ir.rs:1151-1159`，`ConstantPool.addString:692-699` 的 `getOrPut`
/// 口径）逐字同口径，但作用域是**一个 unit**：下标从 0 起，不含任何全局基线、不含其它 unit
/// 的任何字节。
///
/// 与 Kotlin 录制表的差异只在表示：`poolOps` 记录**每次调用**（含被去重命中的调用）并在
/// `adoptSlice` 里用 `prev == null || prev == fresh` 兜「同一旧下标落到两个值」；
/// 本池在 unit 内就把同一值收成一个局部下标，故「局部下标 → 值」天然是函数，一致性检查
/// 结构上恒成立（无信息丢失：指令流里引用同一值的槽共用同一个局部下标）。
///
/// 归并期由 [`Self::commit`] 按装载序逐条目重放进全局 `CodeBuilder`（命中复用旧下标、
/// 新条目才追加），再以返回的映射改写该 unit 的 STRING 槽（[`relink_string_slots`]）。
#[derive(Default, Clone, Debug)]
pub struct LocalStringPool {
    items: Vec<String>,
    /// PERF-13（2026-12-09）：索引键从**整串**降成 `FxHash(值)`。
    ///
    /// 原实现每个新值要 `to_string()` 两次（`items` 一份 + 索引键一份），且键走 SipHash；
    /// 全量 122,288 个 unit 各自建一次池，这部分在发射相位里是纯重复开销。
    /// 碰撞兜底：哈希命中但值不等（或同哈希换了主人）时**线性扫**本池全表 —— 局部池条目
    /// 只有几十到几百，碰撞概率近零，代价可忽略；正确性不依赖哈希质量。
    index: crate::fxhash::FxHashMap<u64, u32>,
}

impl LocalStringPool {
    pub fn new() -> Self {
        Self::default()
    }

    /// 追加字符串（按值去重），返回**局部**下标（`CodeBuilder::string` 的逐字同口径）。
    pub fn intern(&mut self, value: &str) -> u32 {
        let h = crate::fxhash::hash_bytes(value.as_bytes());
        if let Some(&i) = self.index.get(&h) {
            if self.items[i as usize] == value {
                return i;
            }
            // 碰撞路径：本池内线性确认同值是否已在（可能是另一条同哈希值的条目）。
            if let Some((j, _)) = self.items.iter().enumerate().find(|(_, s)| s.as_str() == value) {
                return j as u32;
            }
        }
        let i = self.items.len() as u32;
        self.items.push(value.to_string());
        self.index.insert(h, i);
        i
    }

    /// 池内条数（= 下一个局部下标）。
    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    /// 局部池快照（按首次插入序，去重后）。**这就是「本 unit 首次引入的串池项」列表**。
    pub fn items(&self) -> &[String] {
        &self.items
    }

    /// 归并：按本池序**逐条目**把每一项重放进全局串池（全局 `getOrPut` 按值去重，
    /// 与今天的发射期口径完全一致），返回局部下标 → 全局下标的映射与池边界读数。
    ///
    /// 逐条目有意义：映射表的某一项**可以落在 base 之前**（本 unit 的 `"foo"` 早被前面的
    /// unit 引入过 ⇒ 复用它的全局下标）。这就是不能用 `+base` 的原因
    /// （`Program.adoptSlice:2798-2850` 的 `remapOperand`）。
    ///
    /// **顺序即正确性**：调用方必须按 ADR-006 装载序逐 unit 提交。全局串池的首次出现序
    /// = 「unit 装载序 × unit 内局部池序」，与改动前在 `allocate_unit_pools` 里逐条
    /// `cb.string()` 的首现序逐位相同 —— 这就是产物逐字节相等的前提。
    pub fn commit(self, cb: &mut CodeBuilder) -> StringCommit {
        let base = cb.string_count() as u32;
        let n = self.items.len();
        let mut map = Vec::with_capacity(n);
        // 消费式：局部池的 `String` **移动**进全局池（miss 零分配），本 unit 的池不再逐个析构。
        // 全量 122,288 个 unit × 各自一张局部池 —— 借用版在每轮循环末尾要释放整张池，
        // 实测占了 `units-emit` 里约 1 s 的未计时开销。
        for s in self.items {
            map.push(cb.string_owned(s));
        }
        let after = cb.string_count() as u32;
        debug_assert!(after >= base);
        let introduced = after - base;
        // 全局池增长量不可能超过本池条数（本池已按值去重）。
        debug_assert!(introduced as usize <= n);
        StringCommit {
            base,
            map,
            introduced,
            reused: n as u32 - introduced,
        }
    }
}

/// 一次 unit 串池归并的读数（池边界快照 + 局部→全局映射）。
#[derive(Clone, Debug)]
pub struct StringCommit {
    /// 提交前的全局串池条数 = 本 unit 的**串池基线**（`stringBase` 的实测形态）。
    pub base: u32,
    /// 局部下标 → 全局下标（`map[i]` = 本 unit 第 i 项在全局池里的下标）。
    pub map: Vec<u32>,
    /// 本 unit **首次引入**全局池的条数（= 提交后全局池的增长量）。
    pub introduced: u32,
    /// 命中全局既有项（被去重掉）的条数。
    pub reused: u32,
}

// ---------------------------------------------------------------------------
// 常量池分片（W1-1b）与语句池分片（W1-1b）
// ---------------------------------------------------------------------------

/// 单个 unit 的**局部 i64 常量池**（与 `CodeBuilder::constant`（`ir.rs:1140-1149`，
/// `ConstantPool.addLong:682` 的 `getOrPut` 口径）逐字同口径，作用域是**一个 unit**）。
///
/// 归并：[`Self::commit`] 按本池序逐条目重放进全局池，返回局部→全局映射
/// （命中复用旧下标、新条目才追加；映射项可落在 base 之前，`+base` 会算错）。
#[derive(Default, Clone, Debug)]
pub struct LocalConstPool {
    items: Vec<i64>,
    /// 同 [`LocalStringPool::index`]：`FxHash(值)` 代替整值键（碰撞走线性兜底）。
    index: crate::fxhash::FxHashMap<u64, u32>,
}

impl LocalConstPool {
    pub fn new() -> Self {
        Self::default()
    }

    /// 追加常量（按值去重），返回**局部**下标（`CodeBuilder::constant` 的逐字同口径）。
    pub fn intern(&mut self, value: i64) -> u32 {
        let h = crate::fxhash::hash_bytes(&value.to_le_bytes());
        if let Some(&i) = self.index.get(&h) {
            if self.items[i as usize] == value {
                return i;
            }
            if let Some((j, _)) = self.items.iter().enumerate().find(|(_, v)| **v == value) {
                return j as u32;
            }
        }
        let i = self.items.len() as u32;
        self.items.push(value);
        self.index.insert(h, i);
        i
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn items(&self) -> &[i64] {
        &self.items
    }

    /// 归并：按本池序逐条目重放进全局常量池（`getOrPut` 按值去重），返回映射与池边界读数。
    pub fn commit(self, cb: &mut CodeBuilder) -> ConstCommit {
        let base = cb.constant_count() as u32;
        let n = self.items.len();
        let mut map = Vec::with_capacity(n);
        for v in self.items {
            map.push(cb.constant(v));
        }
        let after = cb.constant_count() as u32;
        debug_assert!(after >= base);
        let introduced = after - base;
        debug_assert!(introduced as usize <= n);
        ConstCommit {
            base,
            map,
            introduced,
            reused: n as u32 - introduced,
        }
    }
}

/// 一次 unit 常量池归并的读数（池边界 + 局部→全局映射）。
#[derive(Clone, Debug)]
pub struct ConstCommit {
    /// 提交前的全局常量池条数 = 本 unit 的**常量池基线**（`longBase` 的实测形态）。
    pub base: u32,
    /// 局部下标 → 全局下标。
    pub map: Vec<u32>,
    /// 本 unit 首次引入全局池的条数。
    pub introduced: u32,
    /// 命中全局既有项的条数。
    pub reused: u32,
}

/// 单个 unit 的**局部语句池**（`Program.addStatement:818-822` 的身份追加口径）。
///
/// **绝不按结构去重**：语句池是「编译顺序」的载体，语句下标会被指令流（marker 的 `a`）
/// 与行表引用；两条字段完全相同的语句也必须各占一条（`ir.rs:1245-1253` 同口径）。
///
/// 归并是身份追加：全局下标恒 = `base + 局部下标`（`+stmtBase` 与逐条目映射在此等价，
/// 单测 [`tests::stmt_identity_append_equals_per_entry_map`] 钉死这条等价）。
///
/// ## 边界（W1-1b 的诚实声明）
///
/// 本池只承载**语句记录本身**。记录以**下标**引用段 3 的段内局部串池与节点区
/// （`Stmt.raw/code/body/arg`），那两个池仍是全局口（`cb.seed_stmt_string` /
/// `cb.intern_stmt_node`，与 `ExprNode` 存值不同）。要把它们也局部化，必须为
/// `StmtBody`/`ArgBody` 全部变体写下标重映射 —— 未在本轮做，登记为 TODO(verify)。
#[derive(Default, Clone, Debug)]
pub struct LocalStmtPool {
    items: Vec<Stmt>,
}

impl LocalStmtPool {
    pub fn new() -> Self {
        Self::default()
    }

    /// 追加一条语句（身份追加，**不去重**），返回本地下标（= 追加序）。
    pub fn push(&mut self, stmt: Stmt) -> u32 {
        let i = self.items.len() as u32;
        self.items.push(stmt);
        i
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn items(&self) -> &[Stmt] {
        &self.items
    }

    /// 归并：按本池序逐条目追加进全局语句池（`CodeBuilder::add_statement`，身份追加），
    /// 返回映射与池边界读数。
    pub fn commit(&self, cb: &mut CodeBuilder) -> StmtCommit {
        let base = cb.stmt_count() as u32;
        let mut map = Vec::with_capacity(self.items.len());
        for s in &self.items {
            map.push(cb.add_statement(s.clone()));
        }
        let after = cb.stmt_count() as u32;
        debug_assert_eq!(after - base, self.items.len() as u32, "语句池是身份追加，增长量必须等于条数");
        StmtCommit {
            base,
            map,
            count: self.items.len() as u32,
        }
    }
}

/// 一次 unit 语句池归并的读数。
#[derive(Clone, Debug)]
pub struct StmtCommit {
    /// 提交前的全局语句池条数 = 本 unit 的**语句池基线**（`stmtBase` 的实测形态）。
    pub base: u32,
    /// 局部下标 → 全局下标（身份追加 ⇒ 恒为 `base + i`）。
    pub map: Vec<u32>,
    /// 本 unit 追加的语句条数。
    pub count: u32,
}

/// 单个 unit 的**局部段 3 arena**（段内串池 + 节点区）。
///
/// 段 3 的两张表装在**同一片** `ExprArena` 里（`CodeBuilder::stmt_arena`），与段 2 的
/// `expr_arena` 同类型但**不共享下标**。`CodeBuilder::swap_stmt_arena` 把全局那片换成空的
/// 之后，unit 发射期的 `seed_stmt_string` / `intern_stmt_node` 全部落在这里（局部下标）。
///
/// 归并顺序与 [`LocalExprPool::commit`] 同构：**先串 → 再节点**。先串是必须的：
/// [`ExprArena::intern`] 命中 memo 时不碰串池，而重放节点时它的串**已经全在**全局池里
/// （局部串池是节点串的超集），于是那些 `intern` 只产生命中、不改池序。
///
/// 与段 2 的差别只有一处：段 3 **没有根表**（语句记录直接引用节点下标，不经过根序号）。
#[derive(Default, Clone, Debug)]
pub struct LocalStmtArena {
    arena: ExprArena,
}

impl LocalStmtArena {
    /// 由「被换出的局部 arena」组装（`CodeBuilder::swap_stmt_arena` 的产物）。
    pub fn from_arena(arena: ExprArena) -> Self {
        Self { arena }
    }

    pub fn string_count(&self) -> usize {
        self.arena.strings().len()
    }

    pub fn node_count(&self) -> usize {
        self.arena.node_count()
    }

    pub fn strings(&self) -> &[String] {
        self.arena.strings()
    }

    pub fn nodes(&self) -> &[crate::ir::ExprNode] {
        self.arena.nodes()
    }

    /// 归并：先串（按值入全局段 3 串池）、再节点（结构相等即命中）。返回两张映射。
    ///
    /// **消费式**：节点从局部 arena **移动**进全局（命中则原地丢弃），全量语料上省掉
    /// 103 万个 `ExprNode` 的深拷贝（每个带 1–3 个 `String`）。顺序与借用版逐位相同。
    pub fn commit(self, cb: &mut CodeBuilder) -> StmtArenaCommit {
        let (strings, nodes) = self.into_strings_nodes();
        let string = seed_all_strings(cb, strings);
        let node = intern_all_nodes(cb, nodes);
        StmtArenaCommit {
            strings: string.len() as u32,
            nodes: node.len() as u32,
            string,
            node,
        }
    }

    /// 消费式取出（段 3 arena → 串表 + 节点表）。归并分项计时与后续并行化共用。
    pub fn into_strings_nodes(self) -> (Vec<String>, Vec<crate::ir::ExprNode>) {
        self.arena.into_parts()
    }
}

/// 段 3 arena 归并第一相：把局部串**按值**灌进全局段 3 串池，返回局部→全局映射。
pub fn seed_all_strings(cb: &mut CodeBuilder, strings: Vec<String>) -> Vec<u32> {
    let mut string_map: Vec<u32> = Vec::with_capacity(strings.len());
    for s in strings {
        string_map.push(cb.seed_stmt_string_owned(s));
    }
    string_map
}

/// 段 3 arena 归并第二相：把局部节点**按结构**灌进全局段 3 节点区，返回局部→全局映射。
///
/// 前置：`seed_all_strings` 已经把同一份 arena 的串全部灌进全局（节点的串都在里面），
/// 所以这里的 `intern` 只产生命中、不改池序。
pub fn intern_all_nodes(cb: &mut CodeBuilder, nodes: Vec<crate::ir::ExprNode>) -> Vec<u32> {
    let mut node_map: Vec<u32> = Vec::with_capacity(nodes.len());
    for mut n in nodes {
        // 子下标恒小于自身（后序），此处必定已映射过。
        n.remap_child_indices(|c| node_map[c as usize]);
        node_map.push(cb.intern_stmt_node(n));
    }
    node_map
}

/// 一次段 3 arena 归并的映射（`string` 供 `Stmt.raw/code` 与 `ArgBody` 串槽，`node` 供节点槽）。
#[derive(Default, Clone, Debug)]
pub struct StmtArenaCommit {
    /// 局部段 3 串池下标 → 全局段 3 串池下标。
    pub string: Vec<u32>,
    /// 局部段 3 节点下标 → 全局段 3 节点下标。
    pub node: Vec<u32>,
    pub strings: u32,
    pub nodes: u32,
}

/// 归并期段 3 的两张「局部 → 全局」映射。
#[derive(Clone, Copy, Debug)]
pub struct StmtMaps<'a> {
    pub string: &'a [u32],
    pub node: &'a [u32],
}

impl LocalStmtPool {
    /// 归并（**段 3 分片版**）：先按 `maps` 把每条语句记录里的局部下标翻成全局下标，
    /// 再按身份追加进全局语句池。
    ///
    /// 「翻下标」而不是「`+stmtBase` 平移」：语句池本身确实是身份追加，但记录**内部**引用的
    /// 段 3 串池/节点区是**按值去重**的（`Program.addStatement` 只保证语句不合并），
    /// 局部串在更早 unit 出现过时就映射回更早的全局下标（可能小于本 unit 的 base）。
    ///
    /// **消费式**：记录移动进全局池，不 clone（205 万条记录，每条带 `Vec`/`Option<Arg>`）。
    pub fn commit_relinked(self, cb: &mut CodeBuilder, maps: &StmtMaps<'_>) -> Result<StmtCommit, String> {
        let base = cb.stmt_count() as u32;
        let count = self.items.len();
        let mut map = Vec::with_capacity(count);
        for mut s in self.items {
            relink_stmt(&mut s, maps)?;
            map.push(cb.add_statement(s));
        }
        let after = cb.stmt_count() as u32;
        debug_assert_eq!(after - base, count as u32, "语句池是身份追加，增长量必须等于条数");
        Ok(StmtCommit {
            base,
            map,
            count: count as u32,
        })
    }
}

/// 把一条语句记录里**所有**段 3 池下标从局部翻成全局（段 3 分片的归并平移）。
///
/// 字段面是枚举穷尽的（`StmtBody` 11 变体 + `ArgBody` 24 变体），编译器兜住新增变体；
/// **串 vs 节点**的归属按生产侧（`family::build_stmt` / `family::build_arg`）逐字段对照
/// 得出——`seed_stmt_string` 出来的走 `string` 表，`lower_node` 出来的走 `node` 表。
///
/// 构建路径不可达的变体（只由解码器产出：`Ref` / `Cases` / `SaveVar` / `HtmlLineEnd` /
/// `If` / `FuncLabel` / `GotoLabel` / `Sharp`）**一律 fail-closed**：
/// （`VarArray` 自 VARI/VARS 定义腿接线起**可达**：名串 / 长度列 / 尾项按标签 5/6 分别归位。）
/// 一旦将来有人给它们加了生产点又忘了在这里分类，会当场报错而不是静默留局部下标进产物。
pub fn relink_stmt_slots(stmts: &mut [Stmt], maps: &StmtMaps<'_>) -> Result<usize, String> {
    for s in stmts.iter_mut() {
        relink_stmt(s, maps)?;
    }
    Ok(stmts.len())
}

fn relink_stmt(s: &mut Stmt, maps: &StmtMaps<'_>) -> Result<(), String> {
    s.raw = map_slot_str(s.raw, maps.string, "Stmt.raw")?;
    s.code = map_slot_str(s.code, maps.string, "Stmt.code")?;
    relink_stmt_body(&mut s.body, s.tag, maps)?;
    if let Some(a) = s.arg.as_mut() {
        relink_arg(a, maps)?;
    }
    Ok(())
}

fn map_slot_str(i: u32, m: &[u32], what: &str) -> Result<u32, String> {
    if i == u32::MAX {
        return Ok(i);
    }
    m.get(i as usize)
        .copied()
        .ok_or_else(|| format!("{what}: 段 3 串下标 {i} 超出本 unit 串池 {}", m.len()))
}

fn map_slot_node(i: u32, m: &[u32], what: &str) -> Result<u32, String> {
    if i == u32::MAX {
        return Ok(i);
    }
    m.get(i as usize)
        .copied()
        .ok_or_else(|| format!("{what}: 段 3 节点下标 {i} 超出本 unit 节点区 {}", m.len()))
}

fn relink_stmt_body(b: &mut StmtBody, tag: u8, maps: &StmtMaps<'_>) -> Result<(), String> {
    use StmtBody as B;
    match b {
        B::NoFields => {}
        B::Print { arg_type, .. } => *arg_type = map_slot_str(*arg_type, maps.string, "Print.argType")?,
        // `ErbcWriter.kt:1193-1196`：类字段先 `ref(dest)` 再 `strings.intern(op.name)`。
        B::Assign { dest, op } => {
            *dest = map_slot_node(*dest, maps.node, "Assign.dest")?;
            *op = map_slot_str(*op, maps.string, "Assign.op")?;
        }
        // 构建路径只出 9 `METHOD`（方法名串）与 37 `DATA`（文本串）；
        // 5/6/7 是「标签/函数名」串（`ErbcWriter` 的 `str(...)`），12/15/23/26/33 是表达式项。
        B::One(x) => {
            *x = match tag {
                5 | 6 | 7 | 9 | 37 => map_slot_str(*x, maps.string, "One(str)")?,
                12 | 15 | 23 | 26 | 33 => map_slot_node(*x, maps.node, "One(node)")?,
                _ => return Err(format!("StmtBody::One 的标签 {tag} 无法判定串/节点归属")),
            }
        }
        B::Returns(v) => {
            for x in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "Returns")?;
            }
        }
        B::If { .. } | B::Case(_) | B::FuncLabel { .. } | B::GotoLabel { .. } | B::Sharp { .. } => {
            return Err(format!(
                "StmtBody 标签 {tag} 只由解码器产出（构建路径不可达），未登记段 3 归并分类"
            ));
        }
    }
    Ok(())
}

fn relink_arg(a: &mut Arg, maps: &StmtMaps<'_>) -> Result<(), String> {
    use ArgBody as A;
    if let Some((s, _)) = a.konst.as_mut() {
        *s = map_slot_str(*s, maps.string, "Arg.konst")?;
    }
    let tag = a.tag;
    match &mut a.body {
        A::Void => {}
        // 45 `SP_VARSIZE` 是变量名串；2/9/10/12/26 是项/表达式下标。
        A::One(x) => {
            *x = match tag {
                45 => map_slot_str(*x, maps.string, "ArgBody::One(str)")?,
                2 | 9 | 10 | 12 | 26 => map_slot_node(*x, maps.node, "ArgBody::One(node)")?,
                _ => return Err(format!("ArgBody::One 的标签 {tag} 无法判定串/节点归属")),
            }
        }
        A::ExprList(v) => {
            for x in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "ExprList")?;
            }
        }
        A::Types(v) => {
            for (_, x) in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "Types")?;
            }
        }
        A::Bit { dest, exprs } => {
            *dest = map_slot_node(*dest, maps.node, "Bit.dest")?;
            for x in exprs.iter_mut() {
                *x = map_slot_node(*x, maps.node, "Bit.exprs")?;
            }
        }
        A::ArraySort { dest, a, b, .. } => {
            *dest = map_slot_node(*dest, maps.node, "ArraySort.dest")?;
            *a = map_slot_node(*a, maps.node, "ArraySort.a")?;
            *b = map_slot_node(*b, maps.node, "ArraySort.b")?;
        }
        A::Call { name, args, params } => {
            *name = map_slot_node(*name, maps.node, "Call.name")?;
            for x in args.iter_mut() {
                *x = map_slot_node(*x, maps.node, "Call.args")?;
            }
            for x in params.iter_mut() {
                *x = map_slot_node(*x, maps.node, "Call.params")?;
            }
        }
        A::DtColumn { dt, column, exprs, .. } => {
            *dt = map_slot_node(*dt, maps.node, "DtColumn.dt")?;
            *column = map_slot_node(*column, maps.node, "DtColumn.column")?;
            for x in exprs.iter_mut() {
                *x = map_slot_node(*x, maps.node, "DtColumn.exprs")?;
            }
        }
        A::Shape(v) => {
            for (x, _) in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "Shape")?;
            }
        }
        A::Set { dest, term, .. } => {
            *dest = map_slot_node(*dest, maps.node, "Set.dest")?;
            *term = map_slot_node(*term, maps.node, "Set.term")?;
        }
        A::SetArray { dest, exprs, strs, .. } => {
            *dest = map_slot_node(*dest, maps.node, "SetArray.dest")?;
            for x in exprs.iter_mut() {
                *x = map_slot_node(*x, maps.node, "SetArray.exprs")?;
            }
            if let Some(v) = strs.as_mut() {
                for x in v.iter_mut() {
                    *x = map_slot_str(*x, maps.string, "SetArray.strs")?;
                }
            }
        }
        A::Times { dest, .. } => *dest = map_slot_node(*dest, maps.node, "Times.dest")?,
        A::U32x2(v) => {
            for x in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "U32x2")?;
            }
        }
        A::U32x3(v) => {
            for (k, x) in v.iter_mut().enumerate() {
                // 28 `SP_HTML_SPLIT` = 目标 / **目标名串** / 序号（`ErbcWriter.kt:1098-1102`）。
                *x = if tag == 28 && k == 1 {
                    map_slot_str(*x, maps.string, "U32x3[1](str)")?
                } else {
                    map_slot_node(*x, maps.node, "U32x3")?
                };
            }
        }
        A::U32x4(v) => {
            for (k, x) in v.iter_mut().enumerate() {
                // 39 `SP_SPLIT` = 目标 / 分隔 / **目标名串** / 序号（`ErbcWriter.kt:1108-1115`）。
                *x = if tag == 39 && k == 2 {
                    map_slot_str(*x, maps.string, "U32x4[2](str)")?
                } else {
                    map_slot_node(*x, maps.node, "U32x4")?
                };
            }
        }
        A::U32x5(v) => {
            for x in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "U32x5")?;
            }
        }
        A::U32x6(v) => {
            for x in v.iter_mut() {
                *x = map_slot_node(*x, maps.node, "U32x6")?;
            }
        }
        // 38 `SP_SORTCHARA`：排序键是 `ref`（表达式节点槽）。
        A::SortChara { key, .. } => *key = map_slot_node(*key, maps.node, "SortChara.key")?,
        // 31 `SP_PRINT_IMG`：三名槽 + `mixedList` 参数列（表达式节点槽；px 位原样）。
        A::PrintImg { name, nameb, namem, parts } => {
            *name = map_slot_node(*name, maps.node, "PrintImg.name")?;
            *nameb = map_slot_node(*nameb, maps.node, "PrintImg.nameb")?;
            *namem = map_slot_node(*namem, maps.node, "PrintImg.namem")?;
            if let Some(v) = parts.as_mut() {
                for (x, _) in v.iter_mut() {
                    *x = map_slot_node(*x, maps.node, "PrintImg.parts")?;
                }
            }
        }
        // 5 `INT_ASIGN` / 6 `STR_ASIGN`（VARI / VARS）：名是语句串池槽；长度列是裸 `i32`、
        // 不指向任何池；尾项两家不同 —— VARI 的初值是**表达式节点**，VARS 的初值是**语句串**
        // （`ErbcWriter.kt:954-964` 的 `internOpt(exp)` 与 `strOpt(value)`）。`NONE_REF` 由
        // `map_slot_*` 原样放行。
        A::VarArray { name, tail, .. } => {
            *name = map_slot_str(*name, maps.string, "VarArray.name")?;
            *tail = match tag {
                5 => map_slot_node(*tail, maps.node, "VarArray.tail(node)")?,
                6 => map_slot_str(*tail, maps.string, "VarArray.tail(str)")?,
                _ => {
                    return Err(format!("ArgBody::VarArray 的标签 {tag} 无法判定串/节点归属"));
                }
            };
        }
        A::Ref { .. } | A::Cases(_) | A::SaveVar { .. } | A::HtmlLineEnd { .. } => {
            return Err(format!("ArgBody 标签 {tag} 只由解码器产出（构建路径不可达），未登记段 3 归并分类"));
        }
    }
    Ok(())
}

/// 一条语句里段 3 池槽的条数（归并读数用；与 [`relink_stmt`] 的字段面同源）。


/// 一个 unit 的四池分片中间表示（W1-1b）+ 段 3 局部 arena（W1-1c）。
#[derive(Default, Clone, Debug)]
pub struct UnitPools {
    pub strings: LocalStringPool,
    pub constants: LocalConstPool,
    pub statements: LocalStmtPool,
    pub expr: LocalExprPool,
    /// 段 3 的段内串池 + 节点区（`Stmt.raw/code` 与 `body/arg` 的池下标指向这里）。
    pub stmt_arena: LocalStmtArena,
}

/// 单个 unit 的**局部表达式池**（段 2：节点 arena + 根表）。
///
/// 三层里 `nodes` 与 `roots` 是 IR（节点存「子节点下标」、根存「节点下标」），
/// **段内局部串池不是 IR** —— 它是写侧按节点序现导出的派生量（`ErbcWriter.writeExpressions:338-358`），
/// 本轮随 arena 一起带出来仅为了在归并期**按原序重放**（顺序本身影响字节）；它不进任何跨 unit 的
/// 去重口径，也不参与 `PoolMaps`。
///
/// 归并顺序照 `Program.kt:702-712` 的 `addExpr`：**先串 → 再节点 → 再根**。节点按 arena 序
/// 逐条重放进全局 arena（子下标先换成全局，于是结构相等的子树在全局 memo 里自然命中，
/// 与「整棵结构去重」等价）；根再按局部根序登记（`expr_root` 按节点下标去重）。
/// `inst.a` 的 `PoolRef::Expr/ExprNullable` 槽存的是**根序号**，故归并平移用根映射。
#[derive(Default, Clone, Debug)]
pub struct LocalExprPool {
    arena: ExprArena,
    roots: Vec<u32>,
}

impl LocalExprPool {
    /// 由「被换出的局部 arena + 局部根表」组装（`CodeBuilder::swap_expr_arena` 的产物）。
    pub fn from_parts(arena: ExprArena, roots: Vec<u32>) -> Self {
        Self { arena, roots }
    }

    pub fn node_count(&self) -> usize {
        self.arena.node_count()
    }

    pub fn root_count(&self) -> usize {
        self.roots.len()
    }

    pub fn string_count(&self) -> usize {
        self.arena.strings().len()
    }

    pub fn nodes(&self) -> &[crate::ir::ExprNode] {
        self.arena.nodes()
    }

    /// 归并：先串、再节点、再根。返回节点/根的映射与读数。
    ///
    /// **消费式**：节点移动进全局 arena（命中丢弃），省掉每个节点一次深拷贝。
    pub fn commit(self, cb: &mut CodeBuilder) -> ExprCommit {
        let nodes_before = cb.expr_node_count();
        let roots_before = cb.expr_count();
        let node_total = self.arena.node_count();
        let root_total = self.roots.len();
        let (strings, nodes) = self.arena.into_parts();
        for s in &strings {
            cb.seed_expr_string(s);
        }
        let mut node_map: Vec<u32> = Vec::with_capacity(node_total);
        for mut n in nodes {
            // 子下标恒小于自身（后序），此处必定已映射过。
            n.remap_child_indices(|c| node_map[c as usize]);
            node_map.push(cb.intern_expr(n));
        }
        let mut root_map: Vec<u32> = Vec::with_capacity(root_total);
        for r in self.roots {
            root_map.push(cb.expr_root(node_map[r as usize]));
        }
        let nodes_after = cb.expr_node_count();
        let roots_after = cb.expr_count();
        ExprCommit {
            node: node_map,
            root: root_map,
            nodes_introduced: (nodes_after - nodes_before) as u32,
            nodes_reused: (node_total + nodes_before - nodes_after) as u32,
            roots_introduced: (roots_after - roots_before) as u32,
            roots_reused: (root_total + roots_before - roots_after) as u32,
        }
    }
}

/// 表达式池归并读数与映射（`node` 供同 unit 内后续交叉引用；指令槽用 `root`）。
#[derive(Default, Clone, Debug)]
pub struct ExprCommit {
    pub node: Vec<u32>,
    pub root: Vec<u32>,
    pub nodes_introduced: u32,
    pub nodes_reused: u32,
    pub roots_introduced: u32,
    pub roots_reused: u32,
}

/// 延后平移用的三池映射（段 0 串 / 段 1 常量 / 段 3 语句）。
///
/// 段 2 的根映射由并行的那一路在 join 之后才提供，故先存这三张、join 时再拼成
/// [`PoolMaps`]（见 `rustcompile.rs` 阶段 C）。
#[derive(Default, Clone, Debug)]
pub struct PoolMaps3 {
    pub string: Vec<u32>,
    pub constant: Vec<u32>,
    pub statement: Vec<u32>,
}

/// 归并期逐池的「局部下标 → 全局下标」映射。**四池全部必填**（不是 `Option`）。
///
/// W1-1b 结束时四池都已分片，`None`（「该池本轮未分片」）已没有真实状态可表达 ——
/// 留着它就是留四个静默错入口：unit 带着**局部下标**一路走到产物里，字节错而不报错。
/// 故此处把「漏传」变成编译错。无该项的 unit 传空切片 `&[]`：任何指向该池的槽都会按越界拒
/// （fail-closed），不会静默留 0。
#[derive(Clone, Copy)]
pub struct PoolMaps<'a> {
    pub string: &'a [u32],
    pub constant: &'a [u32],
    pub statement: &'a [u32],
    pub expr: &'a [u32],
}

/// 按分类表把指令里各池槽的**局部下标**翻成全局下标（W1-1b 的通用归并平移）。
///
/// - [`PoolRef::None`] / [`PoolRef::Function`] 槽原样（`_CALL.a` 由调用方按函数表回填）；
/// - [`PoolRef::ExprNullable`] 的 [`NONE_REF`] 原样放行（`_RETF` 哨兵，历史事故面）；
/// - 其余：必须非负且在**本 unit 该池**的界内，查不到即拒（fail-closed，不许留 0 或跳过）。
pub fn relink_pool_slots<T: SlideInst>(insts: &mut [T], maps: &PoolMaps<'_>) -> Result<usize, String> {
    let t = table();
    let mut touched = 0usize;
    for (pc, inst) in insts.iter_mut().enumerate() {
        let op = inst.op();
        if !(0..=MAX_OPCODE).contains(&op) {
            return Err(format!("指令 pc={pc} 操作码 {op} 越出 0..={MAX_OPCODE}"));
        }
        let rel = t[op as usize];
        if rel.is_empty() {
            continue;
        }
        for slot in 0..3 {
            let r = rel.at(slot)?;
            let map = match r {
                PoolRef::None | PoolRef::Function => continue,
                PoolRef::String => maps.string,
                PoolRef::Constant => maps.constant,
                PoolRef::Statement => maps.statement,
                PoolRef::Expr | PoolRef::ExprNullable => maps.expr,
            };
            let raw = inst.slot(slot);
            if r == PoolRef::ExprNullable && raw == NONE_REF {
                // 哨兵原样放行：平移会让 `_RETF` 静默返回别人的值。
                continue;
            }
            if raw < 0 {
                return Err(format!(
                    "指令 pc={pc} op={op} 的{}引用 {raw} 为负——病态产物（{slot} 槽）",
                    r.pool_name()
                ));
            }
            let mapped = *map.get(raw as usize).ok_or_else(|| {
                format!(
                    "指令 pc={pc} op={op} 的{}局部下标 {raw} 越出本 unit 池界（共 {} 项）",
                    r.pool_name(),
                    map.len()
                )
            })?;
            inst.set_slot(slot, mapped as i32);
            touched += 1;
        }
    }
    Ok(touched)
}

/// 可被归并平移的「指令形」：只要能把操作码与三个槽读出来 / 写回去。
///
/// [`Inst`]（容器指令）与 `family::Pred`（发射期预测指令）都实现它 —— 归并平移因此可以
/// 直接作用在两种载体上，不必为 `Pred` 复制一份指令。
pub trait SlideInst {
    fn op(&self) -> i32;
    fn slot(&self, slot: usize) -> i32;
    fn set_slot(&mut self, slot: usize, value: i32);
}

impl SlideInst for Inst {
    fn op(&self) -> i32 {
        self.op
    }

    fn slot(&self, slot: usize) -> i32 {
        match slot {
            0 => self.a,
            1 => self.b,
            _ => self.c,
        }
    }

    fn set_slot(&mut self, slot: usize, value: i32) {
        match slot {
            0 => self.a = value,
            1 => self.b = value,
            _ => self.c = value,
        }
    }
}

/// 把一个 unit 的指令流里**属于 STRING 槽**的操作数从局部下标翻成全局下标。
///
/// 只按分类表动 [`PoolRef::String`] 槽（1a 的范围）：其余池的槽在本轮仍是全局直写，
/// 不许在这里被顺手平移（1b/1c 各走各的）。返回被改写的槽数。
///
/// fail-closed 三处：操作码越界、STRING 槽为负、局部下标越出本 unit 池界 —— 都是脏产物，
/// 当场拒，不许静默落进别的 unit 的串。
pub fn relink_string_slots<T: SlideInst>(insts: &mut [T], map: &[u32]) -> Result<usize, String> {
    let t = table();
    let mut touched = 0usize;
    for (pc, inst) in insts.iter_mut().enumerate() {
        let op = inst.op();
        if !(0..=MAX_OPCODE).contains(&op) {
            return Err(format!("指令 pc={pc} 操作码 {op} 越出 0..={MAX_OPCODE}"));
        }
        let rel = t[op as usize];
        if rel.is_empty() {
            continue;
        }
        for slot in 0..3 {
            if rel.at(slot)? != PoolRef::String {
                continue;
            }
            let raw = inst.slot(slot);
            if raw < 0 {
                return Err(format!(
                    "指令 pc={pc} op={op} 的字符串池引用 {raw} 为负——病态产物（{slot} 槽）"
                ));
            }
            let mapped = *map.get(raw as usize).ok_or_else(|| {
                format!(
                    "指令 pc={pc} op={op} 的字符串池局部下标 {raw} 越出本 unit 池界（共 {} 项）",
                    map.len()
                )
            })?;
            inst.set_slot(slot, mapped as i32);
            touched += 1;
        }
    }
    Ok(touched)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tsv() -> String {
        std::fs::read_to_string(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/opcodes.tsv"),
        )
        .expect("读 tests/data/opcodes.tsv")
    }

    /// TSV 里的 `(idx, name)` 全表（单源 = Kotlin `Opcode.NAMES`）。
    fn tsv_opcodes() -> Vec<(i32, String)> {
        let text = tsv();
        let mut out = Vec::new();
        for line in text.lines() {
            let line = line.trim_end_matches('\r');
            if !line.starts_with("opcode\t") {
                continue;
            }
            let cols: Vec<&str> = line.split('\t').collect();
            assert_eq!(cols.len(), 4, "opcode 行列数 ≠ 4: {line}");
            out.push((cols[1].parse::<i32>().unwrap(), cols[2].to_string()));
        }
        out
    }

    #[test]
    fn table_covers_every_opcode_and_matches_tsv_count() {
        let ops = tsv_opcodes();
        assert_eq!(ops.len(), TABLE_SIZE, "opcodes.tsv 条数应等于 MAX_OPCODE+1");
        assert_eq!(ops.last().unwrap().0, MAX_OPCODE, "末位操作码应是 MAX_OPCODE");
        assert_eq!(table().len(), TABLE_SIZE);
        for op in 0..=MAX_OPCODE {
            of(op).unwrap_or_else(|e| panic!("操作码 {op} 无分类: {e}"));
        }
        // 越界 = 脏字节，fail-closed。
        assert!(of(-1).is_err());
        assert!(of(MAX_OPCODE + 1).is_err());
    }

    #[test]
    fn key_slots_match_kotlin_relocation_table() {
        let expect = [
            (2, "操作码 _SET_INT.b 是常量池下标", Some(PoolRef::Constant), 1),
            (3, "操作码 _SET_STR.b 是字符串池下标", Some(PoolRef::String), 1),
            (22, "操作码 _CALL.a 是函数表下标", Some(PoolRef::Function), 0),
            (26, "操作码 _PRINT_LITERAL.a 是字符串池下标", Some(PoolRef::String), 0),
            (27, "操作码 _EVAL_INT.a 是表达式池下标", Some(PoolRef::Expr), 0),
            (28, "操作码 _EVAL_STR.a 是表达式池下标", Some(PoolRef::Expr), 0),
            (202, "操作码 _STK_PUSH_IMM.a 是常量池下标", Some(PoolRef::Constant), 0),
            (203, "操作码 _STK_PUSH_STR.a 是字符串池下标", Some(PoolRef::String), 0),
            (207, "操作码 _STK_PUSH_VAR_I.a 是字符串池下标", Some(PoolRef::String), 0),
            (208, "操作码 _STK_PUSH_VAR_S.a 是字符串池下标", Some(PoolRef::String), 0),
            (209, "操作码 _STK_PLUS_VAR_I.a 是字符串池下标", Some(PoolRef::String), 0),
            (210, "操作码 _STK_STORE_VAR_I.a 是字符串池下标", Some(PoolRef::String), 0),
            (211, "操作码 _STK_STORE_VAR_S.a 是字符串池下标", Some(PoolRef::String), 0),
            (244, "操作码 _RETF.a 是表达式池下标（可 NONE_REF）", Some(PoolRef::ExprNullable), 0),
            (246, "操作码 _EVAL_INT_JZ.a 是表达式池下标", Some(PoolRef::Expr), 0),
            (249, "操作码 _EVAL_FLOAT.a 是表达式池下标", Some(PoolRef::Expr), 0),
        ];
        for (op, why, want, slot) in expect {
            let rel = of(op).unwrap();
            let got = rel.at(slot).unwrap();
            assert_eq!(Some(got), want, "{why}（槽 {slot}）");
        }
        // 未列入的槽必须全是 NONE（防「顺手登记」）。
        let only = |op: i32, slot: usize, want: PoolRef| {
            let rel = of(op).unwrap();
            for s in 0..3 {
                if s != slot {
                    assert_eq!(rel.at(s).unwrap(), PoolRef::None, "操作码 {op} 槽 {s} 应为 NONE");
                }
            }
            assert_eq!(rel.at(slot).unwrap(), want, "操作码 {op} 槽 {slot}");
        };
        only(2, 1, PoolRef::Constant);
        only(3, 1, PoolRef::String);
        only(22, 0, PoolRef::Function);
        only(26, 0, PoolRef::String);
        only(244, 0, PoolRef::ExprNullable);
    }

    #[test]
    fn marker_range_a_is_statement_slot() {
        // `OpcodeRelocation.kt:149-152`：isa 语句 marker 29..197 的 a = 语句池。
        for op in 29..=197 {
            let rel = of(op).unwrap();
            assert_eq!(rel.a, PoolRef::Statement, "marker {op}.a 应是语句池下标");
            assert_eq!(rel.b, PoolRef::None, "marker {op}.b 应是 NONE");
            assert_eq!(rel.c, PoolRef::None, "marker {op}.c 应是 NONE");
        }
        // 边界外不是 marker。
        assert_eq!(of(28).unwrap().a, PoolRef::Expr);
        assert_eq!(of(198).unwrap(), OperandRelocation::EMPTY);
    }

    #[test]
    fn c_slot_is_none_across_whole_range() {
        // `OpcodeRelocation.kt:92-96` 的不变量：0..=MAX_OPCODE 全域 c 都是 NONE。
        for op in 0..=MAX_OPCODE {
            assert_eq!(
                of(op).unwrap().c,
                PoolRef::None,
                "操作码 {op} 的 c 槽不是 NONE（该不变量变化必须过人工裁定）"
            );
        }
    }

    #[test]
    fn shift_semantics_per_pool_ref() {
        // NONE：原样（含负值：槽号 / 偏移 / 标签下标 / 标志位都可能为负）。
        assert_eq!(shift(PoolRef::None, 0, 7).unwrap(), 0);
        assert_eq!(shift(PoolRef::None, -3, 7).unwrap(), -3);
        // 四个必存池：+base。
        for r in [
            PoolRef::Constant,
            PoolRef::String,
            PoolRef::Expr,
            PoolRef::Statement,
        ] {
            assert_eq!(shift(r, 0, 7).unwrap(), 7, "{r:?}");
            assert_eq!(shift(r, 5, 7).unwrap(), 12, "{r:?}");
            assert!(shift(r, -1, 7).is_err(), "{r:?} 负值必须 fail-closed");
        }
        // EXPR_NULLABLE：NONE_REF 原样放行（`ModuleLinker.kt:534-535`），其它负值照样拒。
        assert_eq!(shift(PoolRef::ExprNullable, NONE_REF, 7).unwrap(), NONE_REF);
        assert!(shift(PoolRef::ExprNullable, -2, 7).is_err());
        assert_eq!(shift(PoolRef::ExprNullable, 0, 7).unwrap(), 7);
        assert_eq!(shift(PoolRef::ExprNullable, 4, 7).unwrap(), 11);
        // FUNCTION：非负 +base；负值 fail-closed（契约 §2 修正 3）。
        assert_eq!(shift(PoolRef::Function, 0, 7).unwrap(), 7);
        assert_eq!(shift(PoolRef::Function, 242, 7).unwrap(), 249);
        assert!(shift(PoolRef::Function, -1, 7).is_err());
        // 平移越 Int 正域当场拒。
        assert!(shift(PoolRef::String, i32::MAX, 1).is_err());
    }

    #[test]
    fn local_pool_dedups_like_code_builder() {
        let mut p = LocalStringPool::new();
        assert_eq!(p.intern("a"), 0);
        assert_eq!(p.intern("b"), 1);
        assert_eq!(p.intern("a"), 0, "局部池必须按值去重");
        assert_eq!(p.len(), 2);
        assert_eq!(p.items(), ["a".to_string(), "b".to_string()]);
    }

    #[test]
    fn commit_maps_local_to_global_with_dedup_against_base() {
        let mut cb = CodeBuilder::new();
        assert_eq!(cb.string("global0"), 0);
        // unit A：本地 0 = "global0"（命中基线），本地 1 = "fresh"
        let mut a = LocalStringPool::new();
        a.intern("global0");
        a.intern("fresh");
        let ca = a.commit(&mut cb);
        assert_eq!(ca.base, 1, "串池基线快照 = 提交前全局条数");
        assert_eq!(ca.map, vec![0, 1], "命中项映射回既有全局下标");
        assert_eq!(ca.introduced, 1, "只有 fresh 是新引入");
        assert_eq!(ca.reused, 1);
        // unit B：本地 0 = "fresh"（命中 A 引入的项），本地 1 = "later"
        let mut b = LocalStringPool::new();
        b.intern("fresh");
        b.intern("later");
        let cbb = b.commit(&mut cb);
        assert_eq!(cbb.base, 2);
        assert_eq!(cbb.map, vec![1, 2], "A 引入的 fresh 在 B 里映射到全局 1");
        assert_eq!(cbb.introduced, 1);
        assert_eq!(cb.string_count(), 3);
    }

    /// **1a 的等价性钉**：分片（局部池 → 逐条目 commit → relink）与改动前的「unit 发射期
    /// 直写全局池」必须产出**同一份指令流与同一份全局池**。同时钉住「不能 `+base`」：
    /// unit 3 的 `"bar"` 映射到全局 1，而它的 base 是 3（`1 < 3`）。
    #[test]
    fn slice_adopt_matches_direct_global_pool() {
        let corpus: [&[&str]; 3] = [
            &["foo", "bar", "foo"],
            &["foo", "baz", "baz"],
            &["bar", "qux"],
        ];

        // A 路 = 改动前的口径：每个 unit 发射期直接写全局池，指令 b 即全局下标。
        let mut cb_direct = CodeBuilder::new();
        let mut direct_insts: Vec<Vec<Inst>> = Vec::new();
        for unit in corpus {
            let mut insts = Vec::new();
            for s in unit {
                insts.push(Inst::new(3, 0, cb_direct.string(s) as i32, 0));
            }
            direct_insts.push(insts);
        }

        // B 路 = 分片口径：每 unit 局部池（局部下标，0 起），归并期逐条目 commit + relink。
        let mut cb_shard = CodeBuilder::new();
        let mut shard_insts: Vec<Vec<Inst>> = Vec::new();
        let mut commits: Vec<StringCommit> = Vec::new();
        for unit in corpus {
            let mut pool = LocalStringPool::new();
            let mut insts: Vec<Inst> = unit
                .iter()
                .map(|s| Inst::new(3, 0, pool.intern(s) as i32, 0))
                .collect();
            let commit = pool.commit(&mut cb_shard);
            relink_string_slots(&mut insts, &commit.map).unwrap();
            commits.push(commit);
            shard_insts.push(insts);
        }

        // 全局池逐项相同（顺序 + 内容），指令流逐条相同。
        assert_eq!(cb_direct.strings_snapshot(), cb_shard.strings_snapshot());
        for (a, b) in direct_insts.iter().zip(&shard_insts) {
            assert_eq!(a.len(), b.len());
            for (x, y) in a.iter().zip(b.iter()) {
                assert_eq!((x.op, x.b), (y.op, y.b), "指令操作数必须与直写口径一致");
            }
        }

        // 反例钉死：第三条 unit 的两项里，`"bar"` 命中全局 1，**小于**它的 base 3。
        let c2 = &commits[2];
        assert_eq!(c2.base, 3, "unit 3 的串池基线");
        assert_eq!(c2.map, vec![1, 3], "bar 复用全局 1、qux 追加为全局 3");
        assert!(c2.map[0] < c2.base, "映射必须允许落在 base 之前（+base 会算成 3）");
        assert_eq!(c2.introduced, 1);
        assert_eq!(c2.reused, 1);
        // 局部池里的第 0 项若是首次引入，才恰好等于 base + 0；否则绝不等于。
        assert_ne!(c2.map[0] as u32, c2.base + 0);
    }

    #[test]
    fn relink_rewrites_only_string_slots() {
        // 局部下标 0 -> 全局 5；1 -> 全局 9。
        let map = vec![5u32, 9u32];
        let mut insts = vec![
            Inst::new(3, 7, 0, 0),      // _SET_STR: b = 字符串池 → 5
            Inst::new(3, 7, 1, 0),      // _SET_STR: b = 字符串池 → 9
            Inst::new(2, 7, 1, 0),      // _SET_INT: b = 常量池 → 不动（1 不是串池下标）
            Inst::new(29, 1, 0, 0),     // marker: a = 语句池 → 不动
            Inst::new(26, 1, 0, 0),     // _PRINT_LITERAL: a = 字符串池 → 9
            Inst::new(19, -4, 0, 0),    // _JUMP: 相对偏移 → 不动（含负值）
            Inst::new(244, NONE_REF, 0, 0), // _RETF: a 是表达式池（NONE_REF）→ 本轮不动
        ];
        let touched = relink_string_slots(&mut insts, &map).unwrap();
        assert_eq!(touched, 3, "只有三条指令各含一个字符串槽");
        assert_eq!((insts[0].b, insts[0].a), (5, 7));
        assert_eq!((insts[1].b, insts[1].a), (9, 7));
        assert_eq!(insts[2].b, 1, "_SET_INT.b 是常量池，1a 不许动");
        assert_eq!(insts[3].a, 1, "marker.a 是语句池，1a 不许动");
        assert_eq!(insts[4].a, 9, "_PRINT_LITERAL.a 是字符串槽，必须平移");
        assert_eq!(insts[5].a, -4, "_JUMP 相对偏移原样");
        assert_eq!(insts[6].a, NONE_REF, "_RETF 哨兵原样（本轮未接表达式池）");
    }

    #[test]
    fn relink_fails_closed_on_bad_local_index() {
        let map = vec![5u32];
        // 局部下标越出本 unit 池界。
        let mut bad = vec![Inst::new(3, 0, 1, 0)];
        assert!(relink_string_slots(&mut bad, &map).is_err());
        // 负下标。
        let mut neg = vec![Inst::new(3, 0, -1, 0)];
        assert!(relink_string_slots(&mut neg, &map).is_err());
        // 操作码越界。
        let mut oob = vec![Inst::new(250, 0, 0, 0)];
        assert!(relink_string_slots(&mut oob, &map).is_err());
    }

    #[test]
    fn at_rejects_slot_out_of_range() {
        let rel = of(3).unwrap();
        assert!(rel.at(3).is_err());
    }

    // ---------------- W1-1b：常量池 / 语句池 ----------------

    #[test]
    fn const_pool_dedups_and_maps_across_units() {
        let mut cb = CodeBuilder::new();
        assert_eq!(cb.constant(7), 0);
        let mut a = LocalConstPool::new();
        assert_eq!(a.intern(7), 0, "命中基线值 → 本地下标 0");
        assert_eq!(a.intern(42), 1);
        assert_eq!(a.intern(7), 0, "局部池必须按值去重");
        let ca = a.commit(&mut cb);
        assert_eq!(ca.base, 1, "常量池基线快照");
        assert_eq!(ca.map, vec![0, 1], "命中项映射回既有全局下标");
        assert_eq!((ca.introduced, ca.reused), (1, 1));

        let mut b = LocalConstPool::new();
        b.intern(42);
        b.intern(9);
        let cbb = b.commit(&mut cb);
        assert_eq!(cbb.base, 2);
        assert_eq!(cbb.map, vec![1, 2], "42 复用 unit A 的全局 1（< base 2）");
        assert!(cbb.map[0] < cbb.base, "映射必须允许落在 base 之前（+base 会算成 2）");
        assert_eq!(cb.constant_count(), 3);
    }

    /// 语句池：`+stmtBase` 与「逐条目追加」**等价**（身份追加、严禁去重）。
    #[test]
    fn stmt_identity_append_equals_per_entry_map() {
        let mut cb = CodeBuilder::new();
        // 基线已有 4 条（模拟前面的 unit）。
        for _ in 0..4 {
            cb.add_statement(Stmt::default());
        }
        let mut pool = LocalStmtPool::new();
        // 两条**完全相同**的语句也必须各占一条（不许去重）。
        assert_eq!(pool.push(Stmt::default()), 0);
        assert_eq!(pool.push(Stmt::default()), 1);
        let mut third = Stmt::default();
        third.line = 42;
        assert_eq!(pool.push(third), 2);
        let c = pool.commit(&mut cb);
        assert_eq!(c.base, 4);
        assert_eq!(c.count, 3);
        assert_eq!(c.map, vec![4, 5, 6], "身份追加：全局下标 = base + 本地下标");
        // 逐条目映射与 +stmtBase 的等价（逐项断言，不只口头声称）。
        for (i, &g) in c.map.iter().enumerate() {
            assert_eq!(g, c.base + i as u32, "第 {i} 项：逐条目映射 == +stmtBase");
        }
        assert_eq!(cb.stmt_count(), 7, "全局池增长量恒等于本池条数（去重为 0）");
    }

    #[test]
    fn relink_pool_slots_handles_every_sharded_pool() {
        let string = vec![5u32, 9u32];
        let constant = vec![3u32];
        let statement = vec![7u32, 8u32];
        let expr = vec![4u32];
        let maps = PoolMaps {
            string: &string,
            constant: &constant,
            statement: &statement,
            expr: &expr,
        };
        let mut insts = vec![
            Inst::new(3, 9, 1, 0),       // _SET_STR.b = 字符串池 1 → 9
            Inst::new(2, 9, 0, 0),       // _SET_INT.b = 常量池 0 → 3
            Inst::new(29, 1, 0, 0),      // marker.a = 语句池 1 → 8
            Inst::new(202, 0, 0, 0),     // _STK_PUSH_IMM.a = 常量池 0 → 3
            Inst::new(22, 1, 0, 0),      // _CALL.a 是函数表 → 不动
            Inst::new(19, -4, 0, 0),     // _JUMP 相对偏移 → 不动
            Inst::new(244, NONE_REF, 0, 0), // _RETF 哨兵 + expr 本轮未分片 → 不动
            Inst::new(27, 0, 0, 0),      // _EVAL_INT.a 是表达式池，expr=None → 不动
        ];
        let touched = relink_pool_slots(&mut insts, &maps).unwrap();
        assert_eq!(touched, 5, "串 1 + 常量 2 + 语句 1 + 表达式 1");
        assert_eq!(insts[0].b, 9);
        assert_eq!(insts[1].b, 3);
        assert_eq!(insts[2].a, 8);
        assert_eq!(insts[3].a, 3);
        assert_eq!(insts[4].a, 1, "_CALL.a 由函数表回填，归并不碰");
        assert_eq!(insts[5].a, -4);
        assert_eq!(insts[6].a, NONE_REF);
        assert_eq!(insts[7].a, 4, "_EVAL_INT.a = 表达式池局部 0 → 全局 4");
    }

    #[test]
    fn relink_pool_slots_fails_closed() {
        let constant = vec![3u32];
        let empty: Vec<u32> = Vec::new();
        let maps = PoolMaps {
            string: &empty,
            constant: &constant,
            statement: &empty,
            expr: &empty,
        };
        // 常量池局部下标越界。
        let mut oob = vec![Inst::new(2, 0, 1, 0)];
        assert!(relink_pool_slots(&mut oob, &maps).is_err());
        // 负值。
        let mut neg = vec![Inst::new(2, 0, -1, 0)];
        assert!(relink_pool_slots(&mut neg, &maps).is_err());
        // EXPR 非 EXPR_NULLABLE 时的 -1 必须拒（只有 `_RETF` 的 `_RETF.a` 放行 -1）。
        let expr = vec![0u32];
        let maps = PoolMaps {
            string: &empty,
            constant: &empty,
            statement: &empty,
            expr: &expr,
        };
        let mut eval_neg = vec![Inst::new(27, -1, 0, 0)];
        assert!(relink_pool_slots(&mut eval_neg, &maps).is_err(), "_EVAL_INT.a = -1 不是哨兵");
        // 同一映射下 `_RETF.a = -1` 原样放行。
        let mut retf = vec![Inst::new(244, NONE_REF, 0, 0)];
        assert_eq!(relink_pool_slots(&mut retf, &maps).unwrap(), 0);
        assert_eq!(retf[0].a, NONE_REF);
    }

    /// 表达式池分片归并 ≡ 直写全局池：三张表（串 / 节点 / 根）逐项相同。
    ///
    /// 关键口径：**先串 → 再节点 → 再根**（`Program.kt:702-712` 的 `addExpr`）。
    /// 第二个 unit 与第一个 unit 完全重复 ⇒ 节点全命中，根也全命中，全局池不增长。
    #[test]
    fn expr_pool_commit_matches_direct_global_pool() {
        use crate::ir::ExprNode;

        /// 只用「种串 / 登记节点 / 登记根」三动作描述一个 unit 的表达式入池序。
        trait Sink {
            fn seed(&mut self, s: &str);
            fn intern(&mut self, n: ExprNode) -> u32;
            fn root(&mut self, n: u32) -> u32;
        }
        impl Sink for CodeBuilder {
            fn seed(&mut self, s: &str) {
                self.seed_expr_string(s);
            }
            fn intern(&mut self, n: ExprNode) -> u32 {
                self.intern_expr(n)
            }
            fn root(&mut self, n: u32) -> u32 {
                self.expr_root(n)
            }
        }
        /// 分片侧的 unit 局部 arena + 局部根表（生产路径即 `swap_expr_arena` 换出的那两份）。
        #[derive(Default)]
        struct LocalSink {
            arena: ExprArena,
            roots: Vec<u32>,
        }
        impl Sink for LocalSink {
            fn seed(&mut self, s: &str) {
                self.arena.seed_string(s);
            }
            fn intern(&mut self, n: ExprNode) -> u32 {
                self.arena.intern(n)
            }
            fn root(&mut self, n: u32) -> u32 {
                match self.roots.iter().position(|x| *x == n) {
                    Some(i) => i as u32,
                    None => {
                        self.roots.push(n);
                        (self.roots.len() - 1) as u32
                    }
                }
            }
        }

        fn one_unit(s: &mut dyn Sink) {
            s.seed("X");
            let x = s.intern(ExprNode::StrLiteral { value: "X".into(), line: -1, col: 0 });
            let seven = s.intern(ExprNode::IntLiteral { value: 7, line: -1, col: 0 });
            let sum = s.intern(ExprNode::Binary {
                op: "PLUS".into(),
                left: seven,
                right: x,
                operand_type: 0,
                line: -1,
                col: 0,
            });
            s.root(sum);
            s.root(seven);
        }

        // 基线：两个 unit 都直写全局池。
        let mut direct = CodeBuilder::new();
        for _ in 0..2 {
            one_unit(&mut direct);
        }

        // 分片：每个 unit 一套局部池，归并期 `commit` 重放进全局池。
        let mut sharded = CodeBuilder::new();
        for _ in 0..2 {
            let mut local = LocalSink::default();
            one_unit(&mut local);
            let c = LocalExprPool::from_parts(local.arena, local.roots).commit(&mut sharded);
            assert_eq!(
                c.nodes_introduced + c.nodes_reused,
                3,
                "局部 3 个节点必须全部有着落"
            );
        }

        assert_eq!(direct.expr_snapshot(), sharded.expr_snapshot(), "三张表必须逐项相同");
        assert_eq!(direct.expr_node_count(), 3, "第二 unit 全命中，全局只留 3 个节点");
        assert_eq!(direct.expr_count(), 2, "根按节点下标去重：2 条");
    }

    /// 契约 §3.0-7(b)：多 unit 共用**同一** `cb` 时，第二个 unit 的池槽必须指到全局高位。
    ///
    /// 这是唯一能抓出「把局部下标当全局用」的判据 —— 单测若从空池起步，局部序恰好等于
    /// 全局序，缺陷天然不可见（1a 的 `emit_unit` 回归就是这么漏的）。四池全覆盖。
    #[test]
    fn second_unit_slots_become_global_high_water() {
        let mut cb = CodeBuilder::new();

        // unit A：四池各一条，占住全局 0。
        let mut sa = LocalStringPool::new();
        sa.intern("A");
        let mut ca = LocalConstPool::new();
        ca.intern(1);
        let mut ta = LocalStmtPool::new();
        ta.push(Stmt::default());
        let mut ea = ExprArena::default();
        let na = ea.intern(crate::ir::ExprNode::IntLiteral { value: 1, line: -1, col: 0 });
        assert_eq!(
            ea.intern(crate::ir::ExprNode::IntLiteral { value: 1, line: -1, col: 0 }),
            na,
            "同一节点二次 intern 必须命中"
        );
        sa.commit(&mut cb);
        ca.commit(&mut cb);
        ta.commit(&mut cb);
        LocalExprPool::from_parts(ea, vec![na]).commit(&mut cb);

        // unit B：取值全换成**不同**的（否则去重命中会掩盖平移），局部下标仍是 0。
        let mut sb = LocalStringPool::new();
        sb.intern("B");
        let mut cbb = LocalConstPool::new();
        cbb.intern(2);
        let mut tb = LocalStmtPool::new();
        tb.push(Stmt::default());
        let mut eb = ExprArena::default();
        let nb = eb.intern(crate::ir::ExprNode::IntLiteral { value: 2, line: -1, col: 0 });
        let sc = sb.commit(&mut cb);
        let cc = cbb.commit(&mut cb);
        let tc = tb.commit(&mut cb);
        let ec = LocalExprPool::from_parts(eb, vec![nb]).commit(&mut cb);

        // 映射层：B 的局部 0 必须落到全局 1（A 占住 0）。
        assert_eq!(sc.map[0], 1, "串池：局部 0 → 全局 1");
        assert_eq!(cc.map[0], 1, "常量池：局部 0 → 全局 1");
        assert_eq!(tc.map[0], 1, "语句池：局部 0 → 全局 1");
        assert_eq!(ec.root[0], 1, "表达式池：局部根 0 → 全局根 1");

        // 指令层：B 的指令（局部下标 0）经归并后必须写成全局 1，而不是原样 0。
        let mut insts = vec![
            Inst::new(3, 0, 0, 0),  // _SET_STR.b
            Inst::new(2, 0, 0, 0),  // _SET_INT.b
            Inst::new(29, 0, 0, 0), // marker.a
            Inst::new(27, 0, 0, 0), // _EVAL_INT.a
        ];
        let maps = PoolMaps {
            string: &sc.map,
            constant: &cc.map,
            statement: &tc.map,
            expr: &ec.root,
        };
        assert_eq!(relink_pool_slots(&mut insts, &maps).unwrap(), 4);
        for (i, inst) in insts.iter().enumerate() {
            let slot = if i == 0 || i == 1 { inst.b } else { inst.a };
            assert_eq!(slot, 1, "第 {i} 条指令的池槽必须是全局 1");
        }
    }

    /// 一个 unit 的段 3 池写入（覆盖 `build_stmt` 会产出的全部可达形态）。
    ///
    /// 写序照 `ErbcWriter.stmtHead:1262-1275`：`raw` → `code` → 类字段 → 参数记录。
    /// 同一段代码既跑「直写全局」也跑「局部 arena + 归并」，判据是两条路的池逐字段相同。
    fn one_unit_stmt_pools(cb: &mut CodeBuilder, pool: &mut LocalStmtPool) {
        let raw = cb.seed_stmt_string("RESULT = 0");
        let code = cb.seed_stmt_string("SET");
        let zero = cb.intern_stmt_node(crate::ir::ExprNode::IntLiteral { value: 0, line: -1, col: -1 });
        let dest = cb.intern_stmt_node(crate::ir::ExprNode::VarRef {
            name: "RESULT".to_string(),
            sub_key: None,
            operand_type: 0,
            is_no_arg: false,
            is_const: false,
            indices: Vec::new(),
            line: -1,
            col: -1,
        });
        let op = cb.seed_stmt_string("ASSIGNMENT");
        pool.push(Stmt {
            tag: 4,
            line: 7,
            raw,
            code,
            body: StmtBody::Assign { dest, op },
            arg: Some(Arg {
                tag: 36,
                is_const: false,
                konst: Some((cb.seed_stmt_string("konst"), 42)),
                body: ArgBody::Set { dest, term: zero, add_const: 1 },
            }),
        });
        // 打印族（类字段是串，参数体是项）。
        let at = cb.seed_stmt_string("INTEGER");
        let pr = cb.seed_stmt_string("PRINT");
        let raw2 = cb.seed_stmt_string("PRINTFORM 1");
        pool.push(Stmt {
            tag: 2,
            line: 8,
            raw: raw2,
            code: pr,
            body: StmtBody::Print { arg_type: at, bits: 0x200, flag: 0 },
            arg: Some(Arg {
                tag: 3,
                is_const: false,
                konst: None,
                body: ArgBody::ExprList(vec![zero, dest]),
            }),
        });
        // 数据节（`StmtBody::One` 的串形态）+ 返回族（`Returns` 的项形态）。
        let data_code = cb.seed_stmt_string("DATA");
        let text = cb.seed_stmt_string("テキスト");
        let raw3 = cb.seed_stmt_string("DATA テキスト");
        pool.push(Stmt {
            tag: 37,
            line: 9,
            raw: raw3,
            code: data_code,
            body: StmtBody::One(text),
            arg: Some(Arg {
                tag: 2,
                is_const: true,
                konst: None,
                body: ArgBody::One(zero),
            }),
        });
        let ret_code = cb.seed_stmt_string("RETURN");
        let raw4 = cb.seed_stmt_string("RETURN 0");
        pool.push(Stmt {
            tag: 32,
            line: 10,
            raw: raw4,
            code: ret_code,
            body: StmtBody::Returns(vec![zero, crate::ir::NONE_REF]),
            arg: Some(Arg {
                tag: 3,
                is_const: false,
                konst: None,
                body: ArgBody::ExprList(vec![dest]),
            }),
        });
        // 变量名串槽（`SP_VARSIZE`=45 的 `ArgBody::One` 是串，不是项）。
        let vs = cb.seed_stmt_string("SP_VARSIZE");
        let raw5 = cb.seed_stmt_string("VARSIZE RESULT");
        let name = cb.seed_stmt_string("結果変数");
        pool.push(Stmt {
            tag: 1,
            line: 11,
            raw: raw5,
            code: vs,
            body: StmtBody::NoFields,
            arg: Some(Arg {
                tag: 45,
                is_const: false,
                konst: None,
                body: ArgBody::One(name),
            }),
        });
    }

    /// W1-1c 硬判据：段 3 的「局部 arena + 归并平移」必须与「直写全局」逐字段相同。
    ///
    /// 单测从空池起步时局部序恰好等于全局序，缺陷天然不可见（§3.0-7(b) 同款陷阱），
    /// 所以先垫一个「更早 unit」把全局池占住，逼出「局部 0 ≠ 全局 0」+ 跨 unit 串命中。
    #[test]
    fn stmt_shard_commit_matches_direct_global_write() {
        // 直写全局（W1-1c 之前的形态）：段 3 池下标在发射期就是全局下标。
        let mut direct = CodeBuilder::new();
        for _ in 0..2 {
            let mut pool = LocalStmtPool::new();
            one_unit_stmt_pools(&mut direct, &mut pool);
            pool.commit(&mut direct);
        }

        // 分片形态：每 unit 一片空 arena，收尾重放 + 把记录里的局部下标翻成全局。
        let mut sharded = CodeBuilder::new();
        for _ in 0..2 {
            let global = sharded.swap_stmt_arena(ExprArena::default());
            let mut pool = LocalStmtPool::new();
            one_unit_stmt_pools(&mut sharded, &mut pool);
            let local = LocalStmtArena::from_arena(sharded.swap_stmt_arena(global));
            let sa = local.commit(&mut sharded);
            let maps = StmtMaps { string: &sa.string, node: &sa.node };
            pool.commit_relinked(&mut sharded, &maps).unwrap();
        }

        assert_eq!(
            direct.stmt_pool_snapshot(),
            sharded.stmt_pool_snapshot(),
            "段 3 串池 / 节点区 / 语句记录三者必须逐项相同"
        );
        assert_eq!(direct.stmt_count(), 10, "语句身份追加：两条 unit 各 5 条");
    }

    /// 归并平移的 fail-closed：越界下标必须当场报错，不许留局部值进产物。
    #[test]
    fn stmt_relink_rejects_out_of_range() {
        let maps = StmtMaps { string: &[0], node: &[0] };
        let mut s = Stmt { tag: 1, raw: 1, code: 0, ..Default::default() };
        let err = relink_stmt_slots(std::slice::from_mut(&mut s), &maps).unwrap_err();
        assert!(err.contains("超出本 unit 串池"), "串越界文案：{err}");
        let mut s2 = Stmt { tag: 1, raw: 0, code: 0, ..Default::default() };
        s2.body = StmtBody::Returns(vec![NONE_REF as u32, 5]);
        let err = relink_stmt_slots(std::slice::from_mut(&mut s2), &maps).unwrap_err();
        assert!(err.contains("超出本 unit 节点区"), "节点越界文案：{err}");
        // `NONE_REF` 必须原样放行（`_RETF` 哨兵同款）。
        let mut s3 = Stmt { tag: 33, raw: 0, code: 0, ..Default::default() };
        s3.body = StmtBody::Returns(vec![NONE_REF as u32]);
        relink_stmt_slots(std::slice::from_mut(&mut s3), &maps).unwrap();
    }

    /// 构建路径不可达的形态必须 fail-closed（将来加了生产点却没登记分类就当场红）。
    #[test]
    fn stmt_relink_rejects_decoder_only_shapes() {
        let maps = StmtMaps { string: &[0], node: &[0] };
        let mut s = Stmt { tag: 16, raw: 0, code: 0, ..Default::default() };
        s.body = StmtBody::Case(Vec::new());
        let err = relink_stmt_slots(std::slice::from_mut(&mut s), &maps).unwrap_err();
        assert!(err.contains("构建路径不可达"), "文案：{err}");
    }
}

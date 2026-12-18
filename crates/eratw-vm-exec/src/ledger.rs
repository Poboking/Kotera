//! 250 opcode 覆盖台账：行由 `eratw-vm-tables::OPCODES` 驱动，不手抄名字/编号。
//! 覆盖级：Implemented（本 M0 执行器已挂槽并有对拍用例）/ Partial（挂槽但只覆盖别名子集）/
//! Pending（语句类槽缺失或仅共享槽）/ CompileOnly（Internal/Stack/Extension 非语句槽，适配器降级或编译期消化）。
#![forbid(unsafe_code)]

use eratw_vm_tables::{OpcodeClass, OpcodeRow, OPCODES};

/// 单个 opcode 的覆盖级别。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Coverage {
    Implemented,
    Partial,
    Pending,
    CompileOnly,
}

impl Coverage {
    pub fn as_str(self) -> &'static str {
        match self {
            Coverage::Implemented => "implemented",
            Coverage::Partial => "partial",
            Coverage::Pending => "pending",
            Coverage::CompileOnly => "compile_only",
        }
    }
}

/// 一行覆盖记录。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LedgerRow {
    pub id: u16,
    pub name: &'static str,
    pub class: OpcodeClass,
    pub coverage: Coverage,
    pub carrier: &'static str,
}

/// 汇总计数（`total == implemented + partial + pending + compile_only`）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct LedgerSummary {
    pub total: usize,
    pub implemented: usize,
    pub partial: usize,
    pub pending: usize,
    pub compile_only: usize,
}

fn classify(row: &OpcodeRow) -> (Coverage, &'static str) {
    if !row.class.is_statement_class() {
        return (
            Coverage::CompileOnly,
            "非语句槽（Internal/Stack/Extension）：编译期消化或适配器降级，不在 250 槽语句派发面",
        );
    }
    match row.name {
        // 本 lane（k0-exec-m3b）新落地
        "LOOP" => (
            Coverage::Implemented,
            "Site::Loop / OP_LOOP (h_loop)：条件真回 body；无参恒真回跳；CONTINUE 可落 LOOP 行",
        ),
        "RESTART" => (
            Coverage::Implemented,
            "Site::Restart / OP_RESTART (h_restart)：同帧回当前函数入口（局部保留，循环栈截到帧基）",
        ),
        "GOTO" => (
            Coverage::Partial,
            "Site::Goto / OP_GOTO (h_goto)：静态 $标签、当前函数内目标（前/后向均可）；GOTOFORM/TRY* 别名缺",
        ),
        "DATA" => (
            Coverage::Implemented,
            "Site::Data/DataForm / OP_DATA (h_data)，含 DATAFORM 别名：数据表插入延迟求值句柄",
        ),
        "DATALIST" => (
            Coverage::Implemented,
            "Site::DataList/EndList / OP_DATALIST (h_datalist)，含 ENDLIST 别名：多行数据组成组",
        ),
        "STRDATA" => (
            Coverage::Implemented,
            "Site::StrData / OP_STRDATA (h_strdata)：数据表随机取组、延迟求值、'\\n' 连接写回；PRINTDATA 消费未接",
        ),
        "RESETDATA" => (
            Coverage::Partial,
            "Site::ResetData / OP_RESETDATA (h_resetdata)：数据表+局部+全局槽+COUNT；控制台样式/EM 保存池/角色表缺",
        ),
        // k0-exec-m3a2 落地（本 lane 补 DO 站点）
        "BREAK" => (
            Coverage::Implemented,
            "Site::Break / OP_BREAK (h_break)（FOR/REPEAT 补一步；WHILE/DO 直接跳出）",
        ),
        "CONTINUE" => (
            Coverage::Implemented,
            "Site::Continue / OP_CONTINUE (h_continue)（Next/WhileCheck/WhileEnd/Loop）",
        ),
        // M0/M3a 既有
        "REPEAT" => (Coverage::Implemented, "Site::ForInit / OP_FOR (h_for)，含 FOR 别名"),
        "REND" => (Coverage::Implemented, "Site::Next / OP_NEXT (h_next)，含 NEXT 别名"),
        "WHILE" => (Coverage::Implemented, "Site::WhileCheck / OP_WHILE (h_while)"),
        "WEND" => (Coverage::Implemented, "Site::WhileEnd / OP_WEND (h_wend)"),
        "TWAIT" => (Coverage::Implemented, "Site::WaitTime / OP_WAIT_TIME (h_wait_time)"),
        "CALL" => (
            Coverage::Partial,
            "Site::Call/Jump/CallForm（CALL/CALLFORM/JUMP/JUMPFORM）；TRY* 别名缺",
        ),
        "IF" | "ELSEIF" | "SIF" => (
            Coverage::Partial,
            "Site::Branch / Site::JumpIfFalse（条件跳转；依赖适配器折好目标）",
        ),
        "ENDIF" => (
            Coverage::Partial,
            "编译期折成跳转目标，无独立运行时站点；DO 别名（variant 2）= Site::Do / OP_DO 循环头标记 (h_do)",
        ),
        "RETURN" => (Coverage::Partial, "Site::Return（仅无值/整数返回；RETURNF/RETURNFORM 缺）"),
        "SELECTCASE" => (Coverage::Partial, "Site::Switch（整数/字符串/范围/ELSE 用例）"),
        "SET" => (Coverage::Partial, "Site::Assign（标量 Int/Str）；DIM/ERASE/数组缺"),
        "PRINT" => (
            Coverage::Partial,
            "Site::Print/PrintValue/PrintForm（文本/换行/模板占位）；浮点 dotnet 格式化与 PRINTDATA 等别名缺",
        ),
        "WAIT" => (Coverage::Partial, "Site::WaitInput / OP_WAIT_INPUT（仅按键输入等待；时间/任意键形式缺）"),
        _ => (Coverage::Pending, "缺失：语句面未挂槽（见产物缺口表）"),
    }
}

/// 250 行台账（顺序 = `OPCODES` 表顺序，`id` 连续 0..250）。
pub fn ledger() -> Vec<LedgerRow> {
    OPCODES
        .iter()
        .map(|r| {
            let (coverage, carrier) = classify(r);
            LedgerRow {
                id: r.id,
                name: r.name,
                class: r.class,
                coverage,
                carrier,
            }
        })
        .collect()
}

/// 汇总四档计数。
pub fn ledger_summary() -> LedgerSummary {
    let mut s = LedgerSummary::default();
    for row in ledger() {
        s.total += 1;
        match row.coverage {
            Coverage::Implemented => s.implemented += 1,
            Coverage::Partial => s.partial += 1,
            Coverage::Pending => s.pending += 1,
            Coverage::CompileOnly => s.compile_only += 1,
        }
    }
    s
}

/// TSV 导出（id, name, class, coverage, carrier）。
pub fn ledger_tsv() -> String {
    let mut out = String::from("id\tname\tclass\tcoverage\tcarrier\n");
    for row in ledger() {
        out.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\n",
            row.id,
            row.name,
            row.class.name(),
            row.coverage.as_str(),
            row.carrier
        ));
    }
    out
}

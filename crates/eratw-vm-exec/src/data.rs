//! M3b 数据表语义：`DATA` / `DATAFORM` 插入、`DATALIST`..`ENDLIST` 成组、`STRDATA` 读取、`RESETDATA` 复位。
//!
//! 语义锚（C# skia 4.981，只读参考）：
//! - 消费/求值时机：`Process.ScriptProc.cs:837-863`（`STRDATA`：空表 → `JumpTo` 不写变量；否则
//!   `GetNextRand(dataList.Count)` 选组；组内逐行 `(ExpressionArgument)line.Argument.Term.GetStrValue(exm)`，
//!   行间插 `'\n'`，最后 `Var.SetValue(str)`）。DATA 行自身在 C# 不执行（由消费者 `JumpTo(func.JumpTo)` 跳过），
//!   这里落成「登记句柄、消费时求值」。
//! - 成组：`ErbLoader.cs:1466-1499`（单行 DATA/DATAFORM 各自成 len=1 组；DATALIST 开 tempLineList，
//!   DATA/DATAFORM 往 tempLineList 追加，ENDLIST 把 tempLineList 作为一组加入 dataList，空组也保留并仅告警）。
//! - RESETDATA：`Instraction.Child.cs:1955-1968`（`ResetData()` + `ResetStyle()`）→
//!   `VariableEvaluator.cs:1727-1744`（清 EM 保存池 / `SetDefaultLocalValue` / `SetDefaultValue` / 删角色）。
#![forbid(unsafe_code)]

use eratw_vm_types::{ErbError, ErbStr, ExecErrorKind, Value};

use crate::source::*;
use crate::vm::{DataItem, KernelExec};

impl<S: FlatStmtSource> KernelExec<S> {
    /// 记一笔数据表条目开销（Variables 类，每条 8 字节句柄）。
    fn charge_data_item(&mut self) -> Result<(), ErbError> {
        let bytes = core::mem::size_of::<DataItem>() as u64;
        match self.budget.try_charge(eratw_vm_ports::BudgetClass::Variables, bytes) {
            Ok(()) => {
                self.data_charged += bytes;
                Ok(())
            }
            Err(be) => {
                self.record_oom(eratw_vm_ports::BudgetClass::Variables, &be);
                Err(self.poison_error())
            }
        }
    }

    /// 清空数据表并归还 Variables 记账（RESETDATA / 失败 / 调用复位共用）。
    pub(crate) fn clear_data_table(&mut self) {
        self.data_table.clear();
        if self.data_charged > 0 {
            self.budget
                .release(eratw_vm_ports::BudgetClass::Variables, self.data_charged);
            self.data_charged = 0;
        }
    }

    /// `DATA` / `DATAFORM`：向数据表插入一条**未求值**句柄（打开中的 DATALIST 内则追加到当前组）。
    pub(crate) fn insert_data_item(&mut self, item: DataItem) -> Result<(), ErbError> {
        self.charge_data_item()?;
        match &mut self.data_table.open {
            Some(open) => open.push(item),
            None => self.data_table.groups.push(vec![item]),
        }
        Ok(())
    }

    /// `DATALIST`：开启一个多行数据组。不可嵌套（C# `ErbLoader.cs:1086-1090` UnexpectedDatalist：
    /// DATALIST 的父行只能是 PRINTDATA/STRDATA）。
    pub(crate) fn open_data_list(&mut self) -> Result<(), ErbError> {
        if self.data_table.open.is_some() {
            return Err(self.exec_error(ExecErrorKind::SiteMismatch, "datalist nested inside datalist"));
        }
        self.data_table.open = Some(Vec::new());
        Ok(())
    }

    /// `ENDLIST`：闭合当前数据组并压入数据表（空组也保留：C# 仅告警 `DatalistDataIsMissing`，
    /// 仍 `dataList.Add(tempLineList)`，`ErbLoader.cs:1453-1464`）。
    pub(crate) fn close_data_list(&mut self) -> Result<(), ErbError> {
        let Some(group) = self.data_table.open.take() else {
            return Err(self.exec_error(ExecErrorKind::SiteMismatch, "endlist without datalist"));
        };
        self.data_table.groups.push(group);
        Ok(())
    }

    /// `STRDATA dst`：从数据表随机选一组，按序求值并以 `'\n'` 连接写入字符串变量 `dst`。
    ///
    /// - 打开中的 DATALIST 未闭合 → `SiteMismatch`（结构性错误）。
    /// - 空表 → 不写变量直接前进（C# `Process.ScriptProc.cs:840-844`：`dataList.Count == 0` → 仅 `JumpTo`）。
    /// - 选组下标 `next_bound(len)` ∈ `[0, len)`；`groups.get(idx)` 再防越界（表被并发清空等异常态报 InvalidOperand）。
    /// - 组内条目延迟求值：`DataItem::Expr(NO_EXPR)` 视为空串（C# `STR_NULLABLE` 无参 DATA）；
    ///   非字符串求值结果 → `InvalidOperand`。
    pub(crate) fn strdata_select(&mut self, dst: VarRef) -> Result<(), ErbError> {
        if self.data_table.open.is_some() {
            return Err(self.exec_error(ExecErrorKind::SiteMismatch, "strdata while datalist is open"));
        }
        let count = self.data_table.groups.len();
        if count == 0 {
            return Ok(());
        }
        let idx = self.rng.next_bound(count as i64);
        if idx < 0 || idx as usize >= count {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "data table index out of range"));
        }
        let group = self.data_table.groups[idx as usize].clone();
        let mut units: Vec<u16> = Vec::new();
        for (i, item) in group.iter().enumerate() {
            if i > 0 {
                units.push(b'\n' as u16);
            }
            match *item {
                DataItem::Expr(NO_EXPR) => {}
                DataItem::Expr(e) => match self.eval_value(e)? {
                    Value::Str(s) => units.extend_from_slice(s.units()),
                    Value::Int(_) | Value::Real(_) => {
                        return Err(self.exec_error(ExecErrorKind::InvalidOperand, "data expression must be string"))
                    }
                },
                DataItem::Form(f) => {
                    let s = self.expand_form(f)?;
                    units.extend_from_slice(s.units());
                }
            }
        }
        let s = ErbStr::from_units(&units);
        self.charge_string(&s)?;
        self.write_str_var(dst, s)
    }

    /// `RESETDATA`：复位数据表与变量（M3b 的 exec 侧就近映射；缺口见报告 TODO(verify)）。
    ///
    /// 对齐：`VariableEvaluator.ResetData`（`VariableEvaluator.cs:1727-1744`）：
    /// `SetDefaultLocalValue()`（各函数 LOCAL 实例清零）+ `SetDefaultValue()`（数据系数组清零；
    /// 跳过 GLOBAL/GLOBALS，`VariableData.cs:654-655/675-676`）+ `DeleteAllCharacters`；
    /// `RESETDATA_Instruction` 另调 `Console.ResetStyle()`（`Instraction.Child.cs:1965-1966`）。
    ///
    /// FlatImage 差异：没有 GLOBAL/GLOBALS 保留位、没有样式态/角色表/EM 保存池；故
    /// 全局槽（RESULT/COUNT 等数据槽在本镜像的载体）全清、当前帧 locals 清（args 不清，
    /// 对齐 Kotlin `resetLocalValues` 只清 locals；`VariableStore.kt:4428-4447`）、`repeat_count = 0`。
    pub(crate) fn exec_reset_data(&mut self) {
        self.clear_data_table();
        for v in self.locals_int.iter_mut() {
            *v = 0;
        }
        for s in self.locals_str.iter_mut() {
            *s = ErbStr::empty();
        }
        for v in self.globals_int.iter_mut() {
            *v = 0;
        }
        for s in self.globals_str.iter_mut() {
            *s = ErbStr::empty();
        }
        self.repeat_count = 0;
    }
}
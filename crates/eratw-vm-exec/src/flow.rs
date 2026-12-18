//! 控制台输出与打印模板展开（PRINT / PRINTV / PRINTFORM / CALLFORM 名称模板）。
#![forbid(unsafe_code)]

use eratw_vm_types::{ErbError, ErbStr, ExecErrorKind, Value};
use eratw_vm_text::{format_dotnet, DotNetFormatError};

use crate::real_format::format_real_units;
use crate::source::*;
use crate::vm::{ConsoleChunk, KernelExec, PrintKind};

/// 把 PRINT / PRINTV / PRINTFORM（`{}` 与 CALLFORM 模板）里的一项值渲染为 UTF-16：
/// 整数按 `.NET` 空格式 `Int64.ToString()`（`eratw-vm-text::format_dotnet`），
/// 浮点按 C# `double.ToString()`（`real_format::format_real_units`），字符串原样追加。
fn render_value_into(v: &Value, out: &mut Vec<u16>) -> Result<(), DotNetFormatError> {
    match v {
        Value::Int(i) => out.extend(format_dotnet(*i, &[], &[])?),
        Value::Real(r) => format_real_units(r.0, out)?,
        Value::Str(s) => out.extend_from_slice(s.units()),
    }
    Ok(())
}

impl<S: FlatStmtSource> KernelExec<S> {
    /// 展开模板 form（字面片段 + `{...}` 占位求值）为文本并输出。
    pub(crate) fn emit_form(&mut self, form: FormIdx, newline: bool) -> Result<(), ErbError> {
        if form >= self.image().form_count() {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "form index out of range"));
        }
        let f = self.image().form(form);
        if f.template_str as usize >= self.image().string_count() as usize {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "form template out of range"));
        }
        let tmpl: Vec<u16> = self.image().string(f.template_str).to_vec();
        let pool: Vec<ExprIdx> = self.image().expr_pool(form).to_vec();
        let mut units: Vec<u16> = Vec::new();
        let mut pool_idx = 0usize;
        let piece_end = f.piece_start.checked_add(f.piece_len).unwrap_or(u32::MAX);
        let _ = piece_end;
        for k in 0..f.piece_len {
            let p = self.image().form_piece(f.piece_start + k);
            if p.unit_start == u32::MAX {
                let Some(e) = pool.get(pool_idx).copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "form pool short"));
                };
                pool_idx += 1;
                let v = self.eval_value(e)?;
                render_value_into(&v, &mut units).map_err(|_| {
                    self.exec_error(ExecErrorKind::Internal, "dotnet number format rejected empty format")
                })?;
            } else {
                let s = p.unit_start as usize;
                let e = s + p.unit_len as usize;
                if e > tmpl.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "form piece out of range"));
                }
                units.extend_from_slice(&tmpl[s..e]);
            }
        }
        self.emit_units(units, newline)
    }

    /// 展开模板 form 为 ErbStr（CALLFORM 名称）。
    pub(crate) fn expand_form(&mut self, form: FormIdx) -> Result<ErbStr, ErbError> {
        if form >= self.image().form_count() {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "form index out of range"));
        }
        let f = self.image().form(form);
        if f.template_str as usize >= self.image().string_count() as usize {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "form template out of range"));
        }
        let tmpl: Vec<u16> = self.image().string(f.template_str).to_vec();
        let pool: Vec<ExprIdx> = self.image().expr_pool(form).to_vec();
        let mut units: Vec<u16> = Vec::new();
        let mut pool_idx = 0usize;
        for k in 0..f.piece_len {
            let p = self.image().form_piece(f.piece_start + k);
            if p.unit_start == u32::MAX {
                let Some(e) = pool.get(pool_idx).copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "form pool short"));
                };
                pool_idx += 1;
                let v = self.eval_value(e)?;
                render_value_into(&v, &mut units).map_err(|_| {
                    self.exec_error(ExecErrorKind::Internal, "dotnet number format rejected empty format")
                })?;
            } else {
                let s = p.unit_start as usize;
                let e = s + p.unit_len as usize;
                if e > tmpl.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "form piece out of range"));
                }
                units.extend_from_slice(&tmpl[s..e]);
            }
        }
        Ok(ErbStr::from_units(&units))
    }

    pub(crate) fn emit_value_text(&mut self, v: &Value, newline: bool) -> Result<(), ErbError> {
        let mut units: Vec<u16> = Vec::new();
        render_value_into(v, &mut units).map_err(|_| {
            self.exec_error(ExecErrorKind::Internal, "dotnet number format rejected empty format")
        })?;
        self.emit_units(units, newline)
    }

    pub(crate) fn emit_units(&mut self, units: Vec<u16>, newline: bool) -> Result<(), ErbError> {
        let s = ErbStr::from_units(&units);
        self.emit_text(s, newline)
    }

    /// 文本片段一条（空文本也成片段），`newline` 另起一条 Newline 片段。
    pub(crate) fn emit_text(&mut self, s: ErbStr, newline: bool) -> Result<(), ErbError> {
        self.charge_string(&s)?;
        self.push_chunk(PrintKind::Text, s)?;
        if newline {
            self.push_chunk(PrintKind::Newline, ErbStr::empty())?;
        }
        Ok(())
    }

    fn push_chunk(&mut self, kind: PrintKind, text: ErbStr) -> Result<(), ErbError> {
        self.charge_console(core::mem::size_of::<ConsoleChunk>() as u64)?;
        let seq = self.next_seq;
        self.next_seq += 1;
        self.console.push(ConsoleChunk { seq, kind, text });
        Ok(())
    }
}

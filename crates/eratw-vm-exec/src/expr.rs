//! 表达式求值（M0 子集）与变量读写。
#![forbid(unsafe_code)]

use eratw_vm_types::{ErbError, ErbStr, ExecErrorKind, Value};

use crate::source::*;
use crate::vm::KernelExec;

/// 真值判定：只接受数值（Int/Real）；字符串做条件 → 类型错误。
fn truthy(v: &Value) -> Option<bool> {
    match v {
        Value::Int(i) => Some(*i != 0),
        Value::Real(r) => Some(r.0 != 0.0),
        Value::Str(_) => None,
    }
}

fn int_of(v: &Value) -> Option<i64> {
    match v {
        Value::Int(i) => Some(*i),
        _ => None,
    }
}

fn values_eq(a: &Value, b: &Value) -> Option<bool> {
    match (a, b) {
        (Value::Int(x), Value::Int(y)) => Some(x == y),
        (Value::Str(x), Value::Str(y)) => Some(x == y),
        (Value::Real(x), Value::Real(y)) => Some(x.0 == y.0),
        (Value::Int(x), Value::Real(y)) => Some((*x as f64) == y.0),
        (Value::Real(x), Value::Int(y)) => Some(x.0 == (*y as f64)),
        _ => None,
    }
}

/// 有序比较（M3a）：数值提升到 f64；字符串按 UTF-16 code unit 字典序（C# ordinal）。
fn compare_values(a: &Value, b: &Value) -> Option<std::cmp::Ordering> {
    match (a, b) {
        (Value::Int(x), Value::Int(y)) => Some(x.cmp(y)),
        (Value::Real(x), Value::Real(y)) => x.0.partial_cmp(&y.0),
        (Value::Int(x), Value::Real(y)) => (*x as f64).partial_cmp(&y.0),
        (Value::Real(x), Value::Int(y)) => x.0.partial_cmp(&(*y as f64)),
        (Value::Str(x), Value::Str(y)) => Some(x.units().cmp(y.units())),
        _ => None,
    }
}

impl<S: FlatStmtSource> KernelExec<S> {
    pub(crate) fn eval_value(&mut self, e: ExprIdx) -> Result<Value, ErbError> {
        let mut depth = 0u32;
        self.eval(e, &mut depth)
    }

    fn eval(&mut self, e: ExprIdx, depth: &mut u32) -> Result<Value, ErbError> {
        if *depth >= self.cfg().max_expr_depth {
            return Err(self.exec_error(ExecErrorKind::ExpressionDepth, "expression depth exceeded"));
        }
        *depth += 1;
        let r = self.eval_inner(e, depth);
        *depth -= 1;
        r
    }

    fn eval_inner(&mut self, e: ExprIdx, depth: &mut u32) -> Result<Value, ErbError> {
        if e >= self.image().expr_count() {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "expr index out of range"));
        }
        let rec = self.image().expr(e);
        match rec.kind {
            EXPR_INT => Ok(Value::Int(self.image().expr_const(rec.a))),
            EXPR_STR => {
                let sid = self.image().expr_str(rec.a);
                if sid >= self.image().string_count() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "string id out of range"));
                }
                let units = self.image().string(sid).to_vec();
                let s = ErbStr::from_units(&units);
                self.charge_string(&s)?;
                Ok(Value::Str(s))
            }
            EXPR_LOCAL_INT => self.read_int_var(VarRef::LocalInt(rec.a)).map(Value::Int),
            EXPR_LOCAL_STR => self.read_str_var(VarRef::LocalStr(rec.a)).map(Value::Str),
            EXPR_ARG_INT => self.read_int_var(VarRef::ArgInt(rec.a)).map(Value::Int),
            EXPR_ARG_STR => self.read_str_var(VarRef::ArgStr(rec.a)).map(Value::Str),
            EXPR_GLOBAL_INT => self.read_int_var(VarRef::GlobalInt(rec.a)).map(Value::Int),
            EXPR_GLOBAL_STR => self.read_str_var(VarRef::GlobalStr(rec.a)).map(Value::Str),
            EXPR_SYSTEM_COUNT => Ok(Value::Int(self.repeat_count)),
            EXPR_ADD | EXPR_SUB | EXPR_MUL | EXPR_DIV | EXPR_MOD => {
                let av = self.eval(rec.a, depth)?;
                let bv = self.eval(rec.b, depth)?;
                self.numeric_arith(arith_op(rec.kind), av, bv)
            }
            EXPR_EQ | EXPR_NE => {
                let av = self.eval(rec.a, depth)?;
                let bv = self.eval(rec.b, depth)?;
                let eq = match values_eq(&av, &bv) {
                    Some(b) => b,
                    None => {
                        return Err(self.exec_error(ExecErrorKind::InvalidOperand, "comparison type mismatch"))
                    }
                };
                let want = rec.kind == EXPR_EQ;
                Ok(Value::Int(if eq == want { 1 } else { 0 }))
            }
            EXPR_LT | EXPR_LE | EXPR_GT | EXPR_GE => {
                let av = self.eval(rec.a, depth)?;
                let bv = self.eval(rec.b, depth)?;
                let Some(ord) = compare_values(&av, &bv) else {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "comparison operand type mismatch"));
                };
                let r = match rec.kind {
                    EXPR_LT => ord == std::cmp::Ordering::Less,
                    EXPR_LE => ord != std::cmp::Ordering::Greater,
                    EXPR_GT => ord == std::cmp::Ordering::Greater,
                    _ => ord != std::cmp::Ordering::Less,
                };
                Ok(Value::Int(if r { 1 } else { 0 }))
            }
            EXPR_AND => {
                let av = self.eval(rec.a, depth)?;
                let a = match truthy(&av) {
                    Some(b) => b,
                    None => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric")),
                };
                if !a {
                    Ok(Value::Int(0))
                } else {
                    let bv = self.eval(rec.b, depth)?;
                    let b = match truthy(&bv) {
                        Some(b) => b,
                        None => {
                            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"))
                        }
                    };
                    Ok(Value::Int(if b { 1 } else { 0 }))
                }
            }
            EXPR_OR => {
                let av = self.eval(rec.a, depth)?;
                let a = match truthy(&av) {
                    Some(b) => b,
                    None => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric")),
                };
                if a {
                    Ok(Value::Int(1))
                } else {
                    let bv = self.eval(rec.b, depth)?;
                    let b = match truthy(&bv) {
                        Some(b) => b,
                        None => {
                            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"))
                        }
                    };
                    Ok(Value::Int(if b { 1 } else { 0 }))
                }
            }
            EXPR_NOT => {
                let av = self.eval(rec.a, depth)?;
                let a = match truthy(&av) {
                    Some(b) => b,
                    None => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric")),
                };
                Ok(Value::Int(if a { 0 } else { 1 }))
            }
            EXPR_NEG => {
                let av = self.eval(rec.a, depth)?;
                match av {
                    Value::Int(a) if a == i64::MIN => {
                        self.overflow_warnings += 1;
                        Ok(Value::Int(i64::MAX))
                    }
                    Value::Int(a) => Ok(Value::Int(-a)),
                    Value::Real(r) => Ok(Value::Real(eratw_vm_types::ErbReal(-r.0))),
                    _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "numeric operand expected")),
                }
            }
            EXPR_SAFE_ADD | EXPR_SAFE_SUB | EXPR_SAFE_MUL | EXPR_SAFE_DIV | EXPR_SAFE_MOD => {
                let av = self.eval(rec.a, depth)?;
                let bv = self.eval(rec.b, depth)?;
                self.numeric_arith(arith_op(rec.kind - EXPR_SAFE_ADD + EXPR_ADD), av, bv)
            }
            EXPR_SAFE_NEG => {
                let av = self.eval(rec.a, depth)?;
                match av {
                    Value::Int(a) if a == i64::MIN => {
                        self.overflow_warnings += 1;
                        Ok(Value::Int(i64::MAX))
                    }
                    Value::Int(a) => Ok(Value::Int(-a)),
                    Value::Real(r) => Ok(Value::Real(eratw_vm_types::ErbReal(-r.0))),
                    _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "numeric operand expected")),
                }
            }
            EXPR_NAND | EXPR_NOR | EXPR_XOR => {
                let av = self.eval(rec.a, depth)?;
                let Some(a) = truthy(&av) else {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"));
                };
                match rec.kind {
                    EXPR_NAND => {
                        if !a {
                            return Ok(Value::Int(1));
                        }
                        let bv = self.eval(rec.b, depth)?;
                        let Some(b) = truthy(&bv) else {
                            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"));
                        };
                        Ok(Value::Int(if b { 0 } else { 1 }))
                    }
                    EXPR_NOR => {
                        if a {
                            return Ok(Value::Int(0));
                        }
                        let bv = self.eval(rec.b, depth)?;
                        let Some(b) = truthy(&bv) else {
                            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"));
                        };
                        Ok(Value::Int(if b { 0 } else { 1 }))
                    }
                    _ => {
                        let bv = self.eval(rec.b, depth)?;
                        let Some(b) = truthy(&bv) else {
                            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"));
                        };
                        Ok(Value::Int(if a != b { 1 } else { 0 }))
                    }
                }
            }
            EXPR_BIT_AND | EXPR_BIT_OR | EXPR_BIT_XOR | EXPR_SHL | EXPR_SHR => {
                let av = self.eval(rec.a, depth)?;
                let Some(a) = int_of(&av) else {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int operand expected"));
                };
                let bv = self.eval(rec.b, depth)?;
                let Some(b) = int_of(&bv) else {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int operand expected"));
                };
                let v = match rec.kind {
                    EXPR_BIT_AND => a & b,
                    EXPR_BIT_OR => a | b,
                    EXPR_BIT_XOR => a ^ b,
                    EXPR_SHL => a.wrapping_shl(b as u32),
                    _ => a.wrapping_shr(b as u32),
                };
                Ok(Value::Int(v))
            }
            EXPR_BIT_NOT => {
                let av = self.eval(rec.a, depth)?;
                let Some(a) = int_of(&av) else {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int operand expected"));
                };
                Ok(Value::Int(!a))
            }
            EXPR_FLOAT => {
                if rec.a.checked_add(1).map_or(true, |e| e >= self.image().expr_const_count()) {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "float const out of range"));
                }
                let lo = self.image().expr_const(rec.a) as u64 & 0xFFFF_FFFF;
                let hi = self.image().expr_const(rec.a + 1) as u64 & 0xFFFF_FFFF;
                Ok(Value::Real(eratw_vm_types::ErbReal(f64::from_bits(
                    (hi << 32) | lo,
                ))))
            }
            EXPR_STR_ADD => {
                let av = self.eval(rec.a, depth)?;
                let bv = self.eval(rec.b, depth)?;
                match (av, bv) {
                    (Value::Str(x), Value::Str(y)) => {
                        let mut u = Vec::with_capacity(x.len_units() as usize + y.len_units() as usize);
                        u.extend_from_slice(x.units());
                        u.extend_from_slice(y.units());
                        let s = ErbStr::from_units(&u);
                        self.charge_string(&s)?;
                        Ok(Value::Str(s))
                    }
                    _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "string operands expected")),
                }
            }
            EXPR_STR_MUL => {
                let av = self.eval(rec.a, depth)?;
                let bv = self.eval(rec.b, depth)?;
                let (x, n) = match (av, bv) {
                    (Value::Str(x), Value::Int(n)) => (x, n),
                    (Value::Int(n), Value::Str(x)) => (x, n),
                    _ => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "string*int expected")),
                };
                if n < 0 {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "string repeat count negative"));
                }
                if n >= 10_000 {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "string repeat count >= 10000"));
                }
                if x.len_units() == 0 || n == 0 {
                    let empty = ErbStr::from_units(&[]);
                    return Ok(Value::Str(empty));
                }
                let n = n as usize;
                let total = (x.len_units() as usize)
                    .checked_mul(n)
                    .ok_or_else(|| self.exec_error(ExecErrorKind::InvalidOperand, "string repeat overflow"))?;
                // TODO(verify): C# 只限次数 <10000，不设总长度上限；此处保留 M0 的
                // 1M code unit 分配护栏，待 R2 预算/分配器给出字符串上限后移除。
                if total > 1_000_000 {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "string result too large"));
                };
                let mut u = Vec::with_capacity(total);
                for _ in 0..n {
                    u.extend_from_slice(x.units());
                }
                let s = ErbStr::from_units(&u);
                self.charge_string(&s)?;
                Ok(Value::Str(s))
            }
            EXPR_TERNARY => {
                let cv = self.eval(rec.a, depth)?;
                let Some(cond) = truthy(&cv) else {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric"));
                };
                if rec.b.checked_add(1).map_or(true, |e| e >= self.image().expr_const_count()) {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "ternary const out of range"));
                }
                // t/f 下标存在常量槽 rec.b / rec.b+1。
                let t = self.image().expr_const(rec.b) as u32;
                let f = self.image().expr_const(rec.b + 1) as u32;
                self.eval(if cond { t } else { f }, depth)
            }
            EXPR_FUNC_CALL => self.eval_func_call(rec.a, depth),
            _ => Err(self.exec_error(ExecErrorKind::UnsupportedExpression, "unsupported expression kind")),
        }
    }

    /// M3d：函数调用表达式 `name(arg0, arg1, ...)`。
    ///
    /// 解析顺序复刻 Kotlin（`ProcessRuntime.kt:1393-1402` → `Builtins.kt:1370-1389`
    /// → `ErbProgramCompiler.kt:3766-3830`）：
    /// 1. 镜像里存在同名用户函数 → 用户函数优先（复刻 user method 遮蔽同名内建；
    ///    普通 @label 与内建同名在 Kotlin 走内建，这一细分 FlatImage 无标签位，记为 TODO(verify)）；
    /// 2. 名字命中 `eratw-vm-builtins` 活表的纯内建（35 个）→ 先按活表 `min_args`/`max_args`/
    ///    `omit_start` 校验实参个数（Kotlin `checkArity` 在求值实参之前），再求值实参并
    ///    `invoke_named`（`Value` 同 crate 无损直传）；省略槽位（`NO_EXPR`）传 `None`；
    /// 3. 其余：已注册但非纯的宿主内建（如 `RAND`、`STRFIND`）先按活表校验实参个数，
    ///    再经 `invoke_named` 产出规范 `Unsupported` CodeEE；未注册名直接产出
    ///    `未定义的函数 {name}` CodeEE（不吞掉、不返回假值）。
    fn eval_func_call(&mut self, call_idx: u32, depth: &mut u32) -> Result<Value, ErbError> {
        if call_idx >= self.image().call_expr_count() {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "call expr index out of range"));
        }
        let call = self.image().call_expr(call_idx);
        if call.name >= self.image().string_count() {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "call name string out of range"));
        }
        let name_units = self.image().string(call.name).to_vec();
        let name = String::from_utf16_lossy(&name_units);
        if call.arg_start.checked_add(call.arg_len).map_or(true, |e| e > self.image().call_arg_count()) {
            return Err(self.exec_error(ExecErrorKind::InvalidOperand, "call arg range out of range"));
        }

        // 1. 用户函数优先。
        if let Some(fid) = self.image().resolve_function(&name) {
            let mut args: Vec<Value> = Vec::with_capacity(call.arg_len as usize);
            for i in 0..call.arg_len {
                let e = self.image().call_arg(call.arg_start + i);
                if e == NO_EXPR {
                    return Err(self.exec_error(ExecErrorKind::ArgumentCount, "omitted argument in call expression"));
                }
                if e >= self.image().expr_count() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "expr index out of range"));
                }
                args.push(self.eval(e, depth)?);
            }
            return self.call_user_in_expr(fid, args);
        }

        // 2. 内建调用（活注册表解析）。
        match eratw_vm_builtins::resolve_id(&name) {
            Some(id) if eratw_vm_builtins::handler_group(id).is_some() => {
                // 先按个数校验，再求值实参（Kotlin checkArity 先于 evalArgs）。
                eratw_vm_builtins::check_arity(id, call.arg_len as usize)?;
                let mut args: Vec<Option<Value>> = Vec::with_capacity(call.arg_len as usize);
                for i in 0..call.arg_len {
                    let e = self.image().call_arg(call.arg_start + i);
                    if e == NO_EXPR {
                        args.push(None);
                        continue;
                    }
                    if e >= self.image().expr_count() {
                        return Err(self.exec_error(ExecErrorKind::InvalidOperand, "expr index out of range"));
                    }
                    args.push(Some(self.eval(e, depth)?));
                }
                eratw_vm_builtins::invoke_named(&name, &args)
            }
            // 已注册但非纯（宿主内建）：同走个数校验（Kotlin checkArity 先于求值/实现），
            // 再经 invoke_named 产出规范 Unsupported CodeEE（不吞错、不返回假值）。
            Some(id) => {
                eratw_vm_builtins::check_arity(id, call.arg_len as usize)?;
                eratw_vm_builtins::invoke_named(&name, &[])
            }
            // 3. 未定义函数：CodeEE「未定义的函数 {name}」。
            None => eratw_vm_builtins::invoke_named(&name, &[]),
        }
    }

    #[allow(dead_code)]
    pub(crate) fn eval_int(&mut self, e: ExprIdx) -> Result<i64, ErbError> {
        let v = self.eval_value(e)?;
        match int_of(&v) {
            Some(i) => Ok(i),
            None => Err(self.exec_error(ExecErrorKind::InvalidOperand, "int expression expected")),
        }
    }

    pub(crate) fn eval_bool(&mut self, e: ExprIdx) -> Result<bool, ErbError> {
        let v = self.eval_value(e)?;
        match truthy(&v) {
            Some(b) => Ok(b),
            None => Err(self.exec_error(ExecErrorKind::InvalidOperand, "condition must be numeric")),
        }
    }

    /// 连续表达式参数区（arg_start 起 arg_len 个 expr id）。
    pub(crate) fn eval_args(&mut self, arg_start: u16, arg_len: u16) -> Result<Vec<Value>, ErbError> {
        let mut out = Vec::with_capacity(arg_len as usize);
        for i in 0..arg_len as u32 {
            let idx = arg_start as u32 + i;
            out.push(self.eval_value(idx)?);
        }
        Ok(out)
    }

    // ---- 变量读写 ----

    pub(crate) fn read_int_var(&self, var: VarRef) -> Result<i64, ErbError> {
        let oor = || self.exec_error(ExecErrorKind::InvalidOperand, "int variable index out of range");
        match var {
            VarRef::LocalInt(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "local read without frame"));
                };
                if i >= f.int_len {
                    return Err(oor());
                }
                self.locals_int.get((f.int_base + i) as usize).copied().ok_or_else(oor)
            }
            VarRef::ArgInt(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "arg read without frame"));
                };
                if i >= f.arg_int_len {
                    return Err(oor());
                }
                self.args_int.get((f.arg_int_base + i) as usize).copied().ok_or_else(oor)
            }
            VarRef::GlobalInt(i) => self.globals_int.get(i as usize).copied().ok_or_else(oor),
            VarRef::SystemCount => Ok(self.repeat_count),
            _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "not an int variable")),
        }
    }

    pub(crate) fn read_str_var(&self, var: VarRef) -> Result<ErbStr, ErbError> {
        let oor = || self.exec_error(ExecErrorKind::InvalidOperand, "str variable index out of range");
        match var {
            VarRef::LocalStr(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "local read without frame"));
                };
                if i >= f.str_len {
                    return Err(oor());
                }
                self.locals_str.get((f.str_base + i) as usize).cloned().ok_or_else(oor)
            }
            VarRef::ArgStr(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "arg read without frame"));
                };
                if i >= f.arg_str_len {
                    return Err(oor());
                }
                self.args_str.get((f.arg_str_base + i) as usize).cloned().ok_or_else(oor)
            }
            VarRef::GlobalStr(i) => self.globals_str.get(i as usize).cloned().ok_or_else(oor),
            _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "not a str variable")),
        }
    }

    pub(crate) fn write_int_var(&mut self, var: VarRef, v: i64) -> Result<(), ErbError> {
        match var {
            VarRef::LocalInt(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "local write without frame"));
                };
                if i >= f.int_len {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int variable index out of range"));
                }
                let idx = (f.int_base + i) as usize;
                if idx >= self.locals_int.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int variable index out of range"));
                }
                self.locals_int[idx] = v;
                Ok(())
            }
            VarRef::ArgInt(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "arg write without frame"));
                };
                if i >= f.arg_int_len {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int variable index out of range"));
                }
                let idx = (f.arg_int_base + i) as usize;
                if idx >= self.args_int.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int variable index out of range"));
                }
                self.args_int[idx] = v;
                Ok(())
            }
            VarRef::GlobalInt(i) => {
                if (i as usize) >= self.globals_int.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int variable index out of range"));
                }
                self.globals_int[i as usize] = v;
                Ok(())
            }
            _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "not an int variable")),
        }
    }

    pub(crate) fn write_str_var(&mut self, var: VarRef, s: ErbStr) -> Result<(), ErbError> {
        let oor = "str variable index out of range";
        match var {
            VarRef::LocalStr(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "local write without frame"));
                };
                if i >= f.str_len {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, oor));
                }
                let idx = (f.str_base + i) as usize;
                if idx >= self.locals_str.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, oor));
                }
                self.locals_str[idx] = s;
                Ok(())
            }
            VarRef::ArgStr(i) => {
                let Some(f) = self.frames.last().copied() else {
                    return Err(self.exec_error(ExecErrorKind::Internal, "arg write without frame"));
                };
                if i >= f.arg_str_len {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, oor));
                }
                let idx = (f.arg_str_base + i) as usize;
                if idx >= self.args_str.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, oor));
                }
                self.args_str[idx] = s;
                Ok(())
            }
            VarRef::GlobalStr(i) => {
                if (i as usize) >= self.globals_str.len() {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, oor));
                }
                self.globals_str[i as usize] = s;
                Ok(())
            }
            _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "not a str variable")),
        }
    }

    pub(crate) fn assign(&mut self, dst: VarRef, expr: ExprIdx) -> Result<(), ErbError> {
        let v = self.eval_value(expr)?;
        match (dst, v) {
            (VarRef::LocalInt(i), Value::Int(x)) => self.write_int_var(VarRef::LocalInt(i), x),
            (VarRef::LocalStr(i), Value::Str(s)) => self.write_str_var(VarRef::LocalStr(i), s),
            (VarRef::ArgInt(i), Value::Int(x)) => self.write_int_var(VarRef::ArgInt(i), x),
            (VarRef::ArgStr(i), Value::Str(s)) => self.write_str_var(VarRef::ArgStr(i), s),
            (VarRef::GlobalInt(i), Value::Int(x)) => self.write_int_var(VarRef::GlobalInt(i), x),
            (VarRef::GlobalStr(i), Value::Str(s)) => self.write_str_var(VarRef::GlobalStr(i), s),
            _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "assignment type mismatch")),
        }
    }

    pub(crate) fn compound_assign(&mut self, op: u8, dst: VarRef, expr: ExprIdx) -> Result<(), ErbError> {
        let cur = self.read_int_var(dst)?;
        let v = self.eval_value(expr)?;
        let rhs = match int_of(&v) {
            Some(i) => i,
            None => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "int operand expected")),
        };
        let new = match op {
            COP_ADD => self.int_arith(ARITH_ADD, cur, rhs)?,
            COP_SUB => self.int_arith(ARITH_SUB, cur, rhs)?,
            COP_MUL => self.int_arith(ARITH_MUL, cur, rhs)?,
            COP_DIV => self.int_arith(ARITH_DIV, cur, rhs)?,
            _ => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "bad compound op")),
        };
        self.write_int_var(dst, new)
    }

    fn int_arith(&mut self, op: u8, a: i64, b: i64) -> Result<i64, ErbError> {
        Ok(match op {
            ARITH_ADD => {
                if a.checked_add(b).is_none() {
                    self.overflow_warnings += 1;
                }
                a.saturating_add(b)
            }
            ARITH_SUB => {
                if a.checked_sub(b).is_none() {
                    self.overflow_warnings += 1;
                }
                a.saturating_sub(b)
            }
            ARITH_MUL => {
                if a.checked_mul(b).is_none() {
                    self.overflow_warnings += 1;
                }
                a.saturating_mul(b)
            }
            ARITH_DIV => {
                if b == 0 {
                    self.overflow_warnings += 1;
                    0
                } else if a == i64::MIN && b == -1 {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "integer division overflow"));
                } else {
                    a / b
                }
            }
            ARITH_MOD => {
                if b == 0 {
                    self.overflow_warnings += 1;
                    0
                } else if a == i64::MIN && b == -1 {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "integer modulo overflow"));
                } else {
                    a % b
                }
            }
            _ => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "unknown arithmetic op")),
        })
    }

    /// C# 数值提升：双方 INT 走 SafeArithmetic；任一侧 FLOAT 则走 IEEE754 双精度。
    fn numeric_arith(&mut self, op: u8, a: Value, b: Value) -> Result<Value, ErbError> {
        match (a, b) {
            (Value::Int(x), Value::Int(y)) => Ok(Value::Int(self.int_arith(op, x, y)?)),
            (Value::Real(x), Value::Real(y)) => self.float_arith(op, x.0, y.0),
            (Value::Int(x), Value::Real(y)) => self.float_arith(op, x as f64, y.0),
            (Value::Real(x), Value::Int(y)) => self.float_arith(op, x.0, y as f64),
            _ => Err(self.exec_error(ExecErrorKind::InvalidOperand, "numeric operands expected")),
        }
    }

    fn float_arith(&mut self, op: u8, a: f64, b: f64) -> Result<Value, ErbError> {
        let r = match op {
            ARITH_ADD => a + b,
            ARITH_SUB => a - b,
            ARITH_MUL => a * b,
            ARITH_DIV => {
                if b == 0.0 {
                    return Err(self.exec_error(ExecErrorKind::DivisionByZero, "floating division by zero"));
                }
                a / b
            }
            _ => return Err(self.exec_error(ExecErrorKind::InvalidOperand, "modulo not defined for float")),
        };
        Ok(Value::Real(eratw_vm_types::ErbReal(r)))
    }
}

const ARITH_ADD: u8 = 0;
const ARITH_SUB: u8 = 1;
const ARITH_MUL: u8 = 2;
const ARITH_DIV: u8 = 3;
const ARITH_MOD: u8 = 4;

fn arith_op(kind: u8) -> u8 {
    match kind {
        EXPR_ADD => ARITH_ADD,
        EXPR_SUB => ARITH_SUB,
        EXPR_MUL => ARITH_MUL,
        EXPR_DIV => ARITH_DIV,
        _ => ARITH_MOD,
    }
}

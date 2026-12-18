use eratw_vm_builtins::{
    builtin_row, handler_group, invoke_named, invoke_pure, resolve_id, supported_ids,
    table_coverage, PureGroup,
};
use eratw_vm_tables::{builtin_by_name_ci, BuiltinId, BUILTINS};
use eratw_vm_types::Value;

fn i(v: i64) -> Option<Value> {
    Some(Value::Int(v))
}

fn err_msg(e: eratw_vm_types::ErbError) -> String {
    match e {
        eratw_vm_types::ErbError::Code { message, .. } => String::from_utf16_lossy(message.units()),
        other => format!("{other:?}"),
    }
}

#[test]
fn coverage_is_exactly_the_registered_pure_batch() {
    let ids = supported_ids();
    assert_eq!(ids.len(), 35);
    assert_eq!(table_coverage(), (35, BUILTINS.len()));
    for id in &ids {
        let row = builtin_row(*id).unwrap();
        assert!(!row.placeholder, "{} placeholder", row.name);
        assert!(!row.needs_expr_args, "{} lazy args", row.name);
        assert!(matches!(handler_group(*id), Some(PureGroup::Math | PureGroup::Strings | PureGroup::Convert)));
        assert_eq!(resolve_id(row.name), Some(*id));
        assert_eq!(resolve_id(&row.name.to_ascii_lowercase()), Some(*id));
        let table_row = builtin_by_name_ci(row.name).unwrap();
        assert_eq!(table_row.name, row.name);
    }
}

#[test]
fn names_are_folded_without_own_table() {
    assert_eq!(resolve_id("min"), resolve_id("MIN"));
    assert_eq!(invoke_named("min", &[i(9), i(4)]).unwrap(), Value::Int(4));
    assert_eq!(invoke_named("ToStr", &[i(255), Some(Value::Str(eratw_vm_types::ErbStr::from_str("X")))]).unwrap(),
               Value::Str(eratw_vm_types::ErbStr::from_str("FF")));
    assert!(resolve_id("NO_SUCH_PURE_BUILTIN").is_none());
}

#[test]
fn id_dispatch_and_unsupported_separation() {
    let abs = resolve_id("ABS").unwrap();
    assert_eq!(invoke_pure(abs, &[i(-8)]).unwrap(), Value::Int(8));
    let sid = BUILTINS.iter().position(|r| r.name == "STRLENS").unwrap();
    let err = invoke_pure(BuiltinId(sid as u16), &[Some(Value::Int(1))]).unwrap_err();
    let msg = err_msg(err);
    assert!(msg.contains("纯内建未实现"), "{msg}");
}

#[test]
fn arity_errors_use_live_builtin_rows() {
    for (name, args) in [
        ("ABS", vec![]),
        ("ABS", vec![i(1), i(2)]),
        ("MIN", vec![]),
        ("POWER", vec![i(2)]),
    ] {
        let e = invoke_named(name, &args).unwrap_err();
        let m = err_msg(e);
        assert!(m.contains("函数 ") || m.contains("参数"), "{name}: {m}");
    }
    let e = invoke_named("ABS", &[Some(Value::Str(eratw_vm_types::ErbStr::from_str("x")))]).unwrap_err();
    assert!(err_msg(e).contains("需要数值"));
}

#[test]
fn representative_semantics() {
    assert_eq!(invoke_named("UNCHECKED_ADD", &[i(i64::MAX), i(1)]).unwrap(), Value::Int(i64::MIN));
    assert_eq!(invoke_named("GETBOOL", &[i(1)]).is_err(), true);
    assert_eq!(invoke_named("ROUND", &[Some(Value::Real(eratw_vm_types::ErbReal(-1.5)))]).unwrap(),
               Value::Real(eratw_vm_types::ErbReal(-2.0)));
    assert_eq!(invoke_named("INRANGE", &[i(5), i(1), i(10)]).unwrap(), Value::Int(1));
    assert_eq!(invoke_named("SIGN", &[i(0)]).unwrap(), Value::Int(0));
}

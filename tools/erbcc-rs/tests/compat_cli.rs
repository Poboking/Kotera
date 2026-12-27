//! WAVE-18：`--mode compat` / `--allow-parse-failures` / `--require-fold` / `--foreign-corpus` /
//! `--native-plugins` / `--erb-disable` / `--erb-disable-permanent` 的 CLI 参数面（真值入参）。

use erbcc_rs::cmd_compile::parse_args;
use std::fs;
use std::path::PathBuf;

fn tmp(tag: &str) -> PathBuf {
    static SEQ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("kotera_rs_w18_cli_{tag}_{}_{seq}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn base(dir: &std::path::Path) -> Vec<String> {
    vec![
        "--corpus".into(),
        dir.to_string_lossy().into_owned(),
        "--out".into(),
        dir.join("out").to_string_lossy().into_owned(),
    ]
}

fn with(base_args: Vec<String>, extra: &[&str]) -> Vec<String> {
    let mut v = base_args;
    v.extend(extra.iter().map(|s| s.to_string()));
    v
}

fn usage_err(args: &[String]) -> String {
    match parse_args(args) {
        Ok(_) => panic!("应报 Usage，实际解析通过"),
        Err(e) => format!("{e:?}"),
    }
}

#[test]
fn w18_all_new_flags_are_accepted_and_populate_args() {
    let dir = tmp("all");
    let list = dir.join("allow.txt");
    fs::write(&list, "").unwrap();
    let p1 = dir.join("pending.txt");
    fs::write(&p1, "").unwrap();
    let p2 = dir.join("permanent.txt");
    fs::write(&p2, "").unwrap();
    let args = with(
        base(&dir),
        &[
            "--mode", "compat",
            "--allow-parse-failures", list.to_str().unwrap(),
            "--require-fold",
            "--foreign-corpus",
            "--native-plugins", "base,extra",
            "--erb-disable", p1.to_str().unwrap(),
            "--erb-disable-permanent", p2.to_str().unwrap(),
        ],
    );
    let a = parse_args(&args).expect("全套新 flag 应被接受");
    assert_eq!(a.mode, "compat");
    assert_eq!(a.allow_parse_failures.as_deref(), Some(list.as_path()));
    assert!(a.require_fold);
    assert!(a.foreign_corpus);
    assert_eq!(a.native_plugins.as_deref(), Some("base,extra"));
    assert_eq!(a.erb_disable.as_deref(), Some(p1.as_path()));
    assert_eq!(a.erb_disable_permanent.as_deref(), Some(p2.as_path()));
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_defaults_remain_strict_and_off() {
    let dir = tmp("defaults");
    let a = parse_args(&base(&dir)).expect("缺省应通过");
    assert_eq!(a.mode, "strict");
    assert!(a.allow_parse_failures.is_none());
    assert!(!a.require_fold);
    assert!(!a.foreign_corpus);
    assert!(a.native_plugins.is_none());
    assert!(a.erb_disable.is_none());
    assert!(a.erb_disable_permanent.is_none());
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_mode_is_trimmed_and_case_folded() {
    let dir = tmp("case");
    let list = dir.join("allow.txt");
    fs::write(&list, "").unwrap();
    let args = with(base(&dir), &["--mode", " COMPAT ", "--allow-parse-failures", list.to_str().unwrap()]);
    let a = parse_args(&args).expect("trim+lowercase 后应识别");
    assert_eq!(a.mode, "compat");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_rejects_bad_mode() {
    let dir = tmp("badmode");
    let args = with(base(&dir), &["--mode", "loose"]);
    let msg = usage_err(&args);
    assert!(msg.contains("--mode 只能是 strict|compat"), "实际: {msg}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_compat_requires_allow_list() {
    let dir = tmp("nocompatlist");
    let args = with(base(&dir), &["--mode", "compat"]);
    let msg = usage_err(&args);
    assert!(msg.contains("compat 档必须带 --allow-parse-failures"), "实际: {msg}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_strict_rejects_allow_list() {
    let dir = tmp("strictlist");
    let list = dir.join("allow.txt");
    fs::write(&list, "").unwrap();
    let args = with(base(&dir), &["--allow-parse-failures", list.to_str().unwrap()]);
    let msg = usage_err(&args);
    assert!(msg.contains("strict 档不接受容错清单"), "实际: {msg}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_missing_values_report_usage() {
    let dir = tmp("missingvals");
    for (flag, needle) in [
        ("--allow-parse-failures", "--allow-parse-failures 需要清单文件"),
        ("--native-plugins", "--native-plugins 需要参数"),
        ("--erb-disable", "--erb-disable 需要参数"),
        ("--erb-disable-permanent", "--erb-disable-permanent 需要参数"),
        ("--mode", "--mode 需要 strict|compat"),
    ] {
        let args = with(base(&dir), &[flag]);
        let msg = usage_err(&args);
        assert!(msg.contains(needle), "{flag}: 实际 {msg}");
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_non_file_allow_list_reports_usage() {
    let dir = tmp("missinglist");
    let missing = dir.join("nope.txt");
    let args = with(base(&dir), &["--mode", "compat", "--allow-parse-failures", missing.to_str().unwrap()]);
    let msg = usage_err(&args);
    assert!(msg.contains("容错清单不是文件"), "实际: {msg}");
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn w18_missing_corpus_dir_reports_usage() {
    let dir = tmp("nocorpus");
    let missing = dir.join("nope");
    let args = vec!["--corpus".to_string(), missing.to_string_lossy().into_owned()];
    let msg = usage_err(&args);
    assert!(msg.contains("corpus 不是目录"), "实际: {msg}");
    let _ = fs::remove_dir_all(&dir);
}

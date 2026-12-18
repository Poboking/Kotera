//! 桌面端崩溃 / 错误上报：**与 Android 侧同一端点、同一请求头、同一 `text/plain` 线协议**。
//!
//! 口径来源（逐字对齐，改这里前先读那两份）：
//!
//! - `eratw-android/app/src/main/kotlin/com/eratw/port/android/ErrorReportUploader.kt`
//!   —— HTTP 管线：`POST`、`Content-Type: text/plain; charset=utf-8`、两个 `X-Eratw-*` 头、
//!   `2xx` 判成功、失败档 / 崩溃档两套超时、单份体积上限；
//! - `eratw-android/core-vm/src/jvmMain/kotlin/com/eratw/port/core/diag/ErrorReportUpload.kt`
//!   —— 常量与端点合法性的唯一真源（`TOKEN_HEADER` / `NAME_HEADER` / `MAX_BODY_BYTES` /
//!   `TIMEOUT_MS` / `CRASH_TIMEOUT_MS` / 只放 https）；
//! - `eratw-android/tools/report-endpoint/worker.js` —— 端点本体：读 `X-Eratw-Token` 与
//!   `X-Eratw-Report-Name`，正文按内容指纹去重（所以正文里不能塞时间戳以外的易变量噪声）。
//!
//! ## 传输为什么是 curl 子进程
//!
//! 桌面端**不引 TLS 栈**（rustls / native-tls 任一条都会把 release 体积与构建面拉大一截，
//! 还要自己维护根证书），而 Win10 1803+ / macOS / 主流发行版都自带 `curl`。子进程的代价
//! 是一次 `exec`（全局只有崩溃时与显式上报时各一次），换来零新依赖与系统级证书链。
//! 正文走 stdin（`--data-binary @-`）：不碰命令行长度上限，也不做任何 shell 转义。
//!
//! ## 硬性纪律
//!
//! 崩溃路径上的一切都 best-effort：**绝不 panic、绝不再抛**。报告正文不拼大串
//! （backtrace 截断 8 KiB），失败只在 stderr 留一行。

use std::io::Write;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::{SystemTime, UNIX_EPOCH};

/// 共享令牌请求头（与 Android `ErrorReportUpload.TOKEN_HEADER` 同字）。
pub const TOKEN_HEADER: &str = "X-Eratw-Token";

/// 报告文件名请求头（与 Android `ErrorReportUpload.NAME_HEADER` 同字）。
pub const NAME_HEADER: &str = "X-Eratw-Report-Name";

/// 单份报告体积上限：超过**本地拒发**，不浪费玩家流量（与 Android 同值）。
pub const MAX_BODY_BYTES: usize = 256 * 1024;

/// 常规上报超时（毫秒）。
pub const TIMEOUT_MS: u64 = 5_000;

/// 崩溃兜底路径超时（毫秒）：进程要死了，最多等这么久就交回系统崩溃处理。
pub const CRASH_TIMEOUT_MS: u64 = 3_000;

/// 线协议就是纯文本（结尾处理、编码口径与 Android 侧一致）。
const CONTENT_TYPE: &str = "text/plain; charset=utf-8";

/// backtrace 截断上限（字节，按 char 边界切）。
const BACKTRACE_LIMIT: usize = 8 * 1024;

/// 报告正文首行：桌面端身份标记（端点侧一眼区分 Android / 桌面）。
pub const REPORT_FIRST_LINE: &str = "[桌面端] eratw desktop report";

/// 桌面端依赖的系统 curl。
const CURL_PROGRAM: &str = "curl";

/// 允许明文 http 的开关（**仅供本地测试 / 内网调试**，线上报告一律 https）。
const ALLOW_HTTP_ENV: &str = "ERATW_REPORT_ALLOW_HTTP";

/// 上报配置。端点为空 = 通道整体关闭（缺省零行为）。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ReportConfig {
    pub endpoint: Option<String>,
    pub token: String,
    pub name: String,
}

impl ReportConfig {
    /// 从环境变量取：`ERATW_REPORT_ENDPOINT` / `ERATW_REPORT_TOKEN`。
    /// 空串端点等同上报关闭（开发机不设变量即完全离线）。
    pub fn from_env() -> Self {
        let endpoint = std::env::var("ERATW_REPORT_ENDPOINT")
            .ok()
            .filter(|s| !s.trim().is_empty());
        let token = std::env::var("ERATW_REPORT_TOKEN").unwrap_or_default();
        Self {
            endpoint,
            token,
            name: String::new(),
        }
    }

    /// 从 `key=value` 文件取（`#` 开头为注释，空行忽略），键：`endpoint` / `token` / `name`。
    ///
    /// 未知键**报错而不是忽略**：`endpont=` 这种拼错被静默吞掉的结果是「报告永远发不出去，
    /// 且没有任何信号」——宁可启动期就看见一行明确的错误。
    pub fn from_properties(path: &Path) -> Result<Self, String> {
        let text = std::fs::read_to_string(path)
            .map_err(|e| format!("读上报配置 {} 失败: {e}", path.display()))?;
        let mut cfg = Self::default();
        for (idx, raw) in text.lines().enumerate() {
            let line = raw.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let Some((key, value)) = line.split_once('=') else {
                return Err(format!(
                    "{} 第 {} 行不是 key=value：{line}",
                    path.display(),
                    idx + 1
                ));
            };
            let (key, value) = (key.trim(), value.trim());
            match key {
                "endpoint" => {
                    cfg.endpoint = (!value.is_empty()).then(|| value.to_string());
                }
                "token" => cfg.token = value.to_string(),
                "name" => cfg.name = value.to_string(),
                other => {
                    return Err(format!(
                        "{} 第 {} 行未知键 {other}（只认 endpoint / token / name）",
                        path.display(),
                        idx + 1
                    ));
                }
            }
        }
        Ok(cfg)
    }

    /// 通道是否可用：端点必须 `https://` 且不含空白（与 Android `isHttpsEndpoint` 同判）。
    /// `ERATW_REPORT_ALLOW_HTTP=1` 时放行 `http://`，**仅供本地测试**。
    pub fn is_enabled(&self) -> bool {
        self.enabled_endpoint().is_some()
    }

    /// 合法端点（已判 https / http 放行），否则 `None`。
    pub fn enabled_endpoint(&self) -> Option<String> {
        let raw = self.endpoint.as_deref()?.trim();
        if raw.is_empty() || raw.chars().any(char::is_whitespace) {
            return None;
        }
        if raw.starts_with("https://") {
            return Some(raw.to_string());
        }
        if allow_http() && raw.starts_with("http://") {
            return Some(raw.to_string());
        }
        None
    }

    /// 上报用的报告文件名：显式给了就用，否则 `eratw-desktop-report-<epochMillis>.txt`。
    pub fn report_name(&self) -> String {
        let name = self.name.trim();
        if !name.is_empty() {
            return name.to_string();
        }
        format!("eratw-desktop-report-{}.txt", epoch_millis())
    }
}

/// 打一发报告；返回 HTTP 状态码（**只有 2xx 才 Ok**）。
///
/// 失败原因（端点未启用 / 超限拒发 / curl 起不来 / 非 2xx）一律走 `Err`，
/// 调用方只需一行 `eprintln`，不做任何重试——补发窗口在会话层（下次冷启动），不在这里。
pub fn post_report(cfg: &ReportConfig, body: &str) -> Result<u16, String> {
    post_report_with_timeout(cfg, body, TIMEOUT_MS)
}

/// 带超时档的上报（崩溃路径用 [`CRASH_TIMEOUT_MS`]，常规路径用 [`TIMEOUT_MS`]）。
pub fn post_report_with_timeout(
    cfg: &ReportConfig,
    body: &str,
    timeout_ms: u64,
) -> Result<u16, String> {
    let endpoint = cfg.enabled_endpoint().ok_or_else(|| {
        format!("上报端点未启用（需 https:// 且无空白；本地测试可设 {ALLOW_HTTP_ENV}=1 放行 http）")
    })?;
    if body.len() > MAX_BODY_BYTES {
        return Err(format!(
            "报告 {} B 超过单份上限 {} B，本地拒发",
            body.len(),
            MAX_BODY_BYTES
        ));
    }

    let mut cmd = Command::new(CURL_PROGRAM);
    cmd.arg("-sS")
        .arg("-m")
        .arg(format!("{:.3}", timeout_ms.max(1) as f64 / 1000.0))
        .arg("-o")
        .arg("-")
        .arg("-w")
        .arg("\n%{http_code}")
        .arg("-X")
        .arg("POST")
        // Android 侧（HttpURLConnection）不发 Expect，这里显式关掉：线协议要对齐，
        // 也免掉 curl 对 >1 KiB 正文先等 100-continue 的那 1 秒。
        .arg("-H")
        .arg("Expect:")
        .arg("-H")
        .arg(format!("Content-Type: {CONTENT_TYPE}"))
        .arg("-H")
        .arg(format!("{TOKEN_HEADER}: {}", cfg.token))
        .arg("-H")
        .arg(format!("{NAME_HEADER}: {}", cfg.report_name()))
        .arg("--data-binary")
        .arg("@-")
        .arg(&endpoint);
    if is_loopback_endpoint(&endpoint) {
        // 环回地址永远不该经过宿主注入的 http_proxy（否则本地测试被代理 502 掉）。
        cmd.arg("--noproxy").arg("*");
    }
    cmd.stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut child = cmd
        .spawn()
        .map_err(|e| format!("启动 curl 失败（桌面端依赖系统 curl）：{e}"))?;
    let mut stdin = child
        .stdin
        .take()
        .ok_or_else(|| "curl 的 stdin 打不开".to_string())?;
    let payload = body.to_owned();
    // 正文可能大于管道缓冲（64 KiB），必须在等待子进程的同时写，否则双向堵死。
    // curl 提前退出（连不上 / 超时）时这里只拿到 EPIPE，按失败路径处理即可。
    let writer = std::thread::spawn(move || {
        let _ = stdin.write_all(payload.as_bytes());
    });
    let out = child
        .wait_with_output()
        .map_err(|e| format!("等待 curl 失败：{e}"))?;
    let _ = writer.join();

    // `-o -` 把响应体也吐到 stdout，末尾才是 `-w` 给的状态码：从后往前取第一条数字行。
    let stdout = String::from_utf8_lossy(&out.stdout);
    let code = stdout
        .lines()
        .rev()
        .map(str::trim)
        .find(|line| !line.is_empty())
        .and_then(|line| line.parse::<u16>().ok())
        .filter(|code| *code != 0);
    let Some(code) = code else {
        return Err(format!(
            "curl 未给出 HTTP 状态（exit={}）：{}",
            out.status.code().unwrap_or(-1),
            tail(&String::from_utf8_lossy(&out.stderr), 400)
        ));
    };
    if !(200..300).contains(&code) {
        return Err(format!("端点返回 HTTP {code}"));
    }
    Ok(code)
}

/// 组一份桌面端报告：`text/plain` 全文，首行 [`REPORT_FIRST_LINE`]。
///
/// 节次序固定（版本 / OS / GPU / 类型 / 消息 / backtrace / 时间戳）——端点侧按行解析，
/// 次序变了就等于换了协议。**不 panic**：全部拼接都是 String 追加，backtrace 按 char 边界截断。
pub fn desktop_report(kind: &str, message: &str, backtrace: &str, gpu: &str, os: &str) -> String {
    let mut out = String::with_capacity(1024 + backtrace.len().min(BACKTRACE_LIMIT));
    out.push_str(REPORT_FIRST_LINE);
    out.push('\n');
    out.push_str(&format!("版本: {}\n", env!("CARGO_PKG_VERSION")));
    out.push_str(&format!("OS: {os}\n"));
    out.push_str(&format!("GPU: {}\n", one_line(gpu)));
    out.push_str(&format!("类型: {}\n", one_line(kind)));
    out.push_str(&format!("消息: {}\n", one_line(message)));
    out.push_str("backtrace:\n");
    let (head, cut) = truncate_utf8(backtrace, BACKTRACE_LIMIT);
    out.push_str(head);
    if !head.is_empty() && !head.ends_with('\n') {
        out.push('\n');
    }
    if cut > 0 {
        out.push_str(&format!("…[backtrace 截断 {cut} B]\n"));
    }
    out.push_str(&format!("时间戳: {} (UTC epoch ms)\n", epoch_millis()));
    out
}

/// 装一个 panic hook：抓 payload + backtrace + 位置，组报告、**同步**打一发
/// （崩溃档超时 [`CRASH_TIMEOUT_MS`]），失败只往 stderr 写一行，然后交回上一个 hook。
///
/// 只在 `main` 开头调一次（`set_hook` 是全局状态，重复装会把别人的 hook 串成链）。
pub fn install_panic_hook(cfg: ReportConfig, gpu: String) {
    let prev = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let message = payload_text(info);
        let location = match info.location() {
            Some(loc) => format!("{}:{}:{}", loc.file(), loc.line(), loc.column()),
            None => "<未知位置>".to_string(),
        };
        // 崩溃现场只此一次机会：backtrace 在 hook 里显式抓（RUST_BACKTRACE 未必开着）。
        let trace = format!(
            "位置: {location}\n{}",
            std::backtrace::Backtrace::force_capture()
        );
        let body = desktop_report("panic", &message, &trace, &gpu, &os_name());
        match cfg.enabled_endpoint() {
            Some(_) => match post_report_with_timeout(&cfg, &body, CRASH_TIMEOUT_MS) {
                Ok(code) => note(&format!("eratw: 崩溃报告已上报（HTTP {code}）")),
                Err(e) => note(&format!("eratw: 崩溃报告上报失败：{e}")),
            },
            None => note("eratw: 崩溃报告未上报（端点未配置）"),
        }
        prev(info);
    }));
}

/// 平台标识（OS + 架构）。
fn os_name() -> String {
    format!("{}-{}", std::env::consts::OS, std::env::consts::ARCH)
}

/// panic payload 转文本（`&str` / `String` / 其它）。
fn payload_text(info: &std::panic::PanicHookInfo<'_>) -> String {
    let payload = info.payload();
    if let Some(text) = payload.downcast_ref::<&str>() {
        return (*text).to_string();
    }
    if let Some(text) = payload.downcast_ref::<String>() {
        return text.clone();
    }
    "<非字符串 panic payload>".to_string()
}

/// 按 char 边界截断，返回（前段，被切掉的字节数）。切点不在边界上时往前退一步。
fn truncate_utf8(text: &str, limit: usize) -> (&str, usize) {
    if text.len() <= limit {
        return (text, 0);
    }
    let mut cut = limit;
    while cut > 0 && !text.is_char_boundary(cut) {
        cut -= 1;
    }
    (&text[..cut], text.len() - cut)
}

/// 取尾部最多 `limit` 字节（char 边界安全），用于把子进程 stderr 收进一行错误。
fn tail(text: &str, limit: usize) -> &str {
    if text.len() <= limit {
        return text;
    }
    let mut start = text.len() - limit;
    while start < text.len() && !text.is_char_boundary(start) {
        start += 1;
    }
    &text[start..]
}

/// 多行字段压成一行（`\n` 转义成两个字面字符），免得报告节结构被消息里的换行打断。
fn one_line(text: &str) -> String {
    if !text.contains(['\n', '\r']) {
        return text.to_string();
    }
    text.replace("\r\n", "\\n")
        .replace('\n', "\\n")
        .replace('\r', "\\n")
}

/// 写一行 stderr：**忽略错误**（hook 里 `eprintln!` 在 stderr 坏掉时会 panic → abort）。
fn note(msg: &str) {
    let _ = writeln!(std::io::stderr().lock(), "{msg}");
}

fn epoch_millis() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

/// 是否环回端点（`127.0.0.1` / `::1` / `localhost`）——只有它们强制 `--noproxy`。
fn is_loopback_endpoint(endpoint: &str) -> bool {
    let after_scheme = endpoint
        .split_once("://")
        .map(|(_, rest)| rest)
        .unwrap_or(endpoint);
    let authority = after_scheme.split('/').next().unwrap_or(after_scheme);
    let host = if let Some(rest) = authority.strip_prefix('[') {
        rest.split(']').next().unwrap_or(rest)
    } else {
        authority.split(':').next().unwrap_or(authority)
    };
    matches!(host, "127.0.0.1" | "::1" | "localhost")
}

/// 是否放行明文 http（见 [`ALLOW_HTTP_ENV`]）。
fn allow_http() -> bool {
    match std::env::var(ALLOW_HTTP_ENV) {
        Ok(v) => matches!(v.trim(), "1" | "true" | "TRUE" | "yes"),
        Err(_) => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::resources::testutil::{env_lock, TempDir};
    use std::io::{Read, Write};
    use std::sync::mpsc;

    /// 迷你 HTTP sink：收一条请求，把（head, body）回传，然后回 `status`。
    fn spawn_sink(status: u16) -> (String, mpsc::Receiver<(String, String)>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("起本地 sink");
        let addr = listener.local_addr().expect("sink 地址");
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let Ok((mut stream, _)) = listener.accept() else {
                return;
            };
            let mut raw: Vec<u8> = Vec::with_capacity(8192);
            let mut buf = [0u8; 4096];
            let head_len = loop {
                if let Some(pos) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                    break pos + 4;
                }
                match stream.read(&mut buf) {
                    Ok(0) | Err(_) => break raw.len(),
                    Ok(n) => raw.extend_from_slice(&buf[..n]),
                }
            };
            let head = String::from_utf8_lossy(&raw[..head_len]).into_owned();
            let mut body = raw[head_len..].to_vec();
            let lower = head.to_ascii_lowercase();
            if lower.contains("transfer-encoding: chunked") {
                while !body.ends_with(b"0\r\n\r\n") {
                    match stream.read(&mut buf) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => body.extend_from_slice(&buf[..n]),
                    }
                }
            } else {
                let want = lower
                    .split_once("content-length:")
                    .and_then(|(_, rest)| {
                        rest.trim_start()
                            .split(|c: char| !c.is_ascii_digit())
                            .next()
                    })
                    .and_then(|digits| digits.parse::<usize>().ok())
                    .unwrap_or(0);
                while body.len() < want {
                    match stream.read(&mut buf) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => body.extend_from_slice(&buf[..n]),
                    }
                }
            }
            let reply =
                format!("HTTP/1.1 {status} OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok");
            let _ = stream.write_all(reply.as_bytes());
            let _ = stream.flush();
            let _ = tx.send((head, String::from_utf8_lossy(&body).into_owned()));
        });
        (format!("http://{addr}/report"), rx)
    }

    #[test]
    fn post_report_wire_matches_android() {
        let _guard = env_lock();
        std::env::set_var(ALLOW_HTTP_ENV, "1");
        let (endpoint, rx) = spawn_sink(200);
        let cfg = ReportConfig {
            endpoint: Some(endpoint),
            token: "tok-abc".to_string(),
            name: "eratw-desktop-report-42.txt".to_string(),
        };
        assert!(cfg.is_enabled(), "http 端点已放行，应视为启用");

        let os = "windows-x86_64";
        let body = desktop_report("panic", "boom\n第二行", "frame0\nframe1", "adapter-x", os);
        let code = post_report(&cfg, &body).expect("本地 sink 应回 200");
        assert_eq!(code, 200);

        let (head, echoed) = rx
            .recv_timeout(std::time::Duration::from_secs(10))
            .expect("sink 未收到请求");
        assert!(
            head.starts_with("POST /report HTTP/1.1\r\n"),
            "请求行不是 POST /report：{}",
            head.lines().next().unwrap_or("")
        );
        assert!(
            head.contains("X-Eratw-Token: tok-abc"),
            "缺令牌头：\n{head}"
        );
        assert!(
            head.contains("X-Eratw-Report-Name: eratw-desktop-report-42.txt"),
            "缺文件名头：\n{head}"
        );
        assert!(
            head.to_ascii_lowercase()
                .contains("content-type: text/plain; charset=utf-8"),
            "Content-Type 不符：\n{head}"
        );
        assert!(!head.to_ascii_lowercase().contains("expect: 100-continue"));
        assert!(
            echoed.starts_with(REPORT_FIRST_LINE),
            "正文首行不是身份标记：{echoed}"
        );
        assert!(echoed.contains("panic"), "正文缺崩溃类型：{echoed}");
        assert!(echoed.contains(os), "正文缺 OS：{echoed}");
        assert!(
            echoed.contains("boom\\n第二行"),
            "多行消息应压成一行：{echoed}"
        );

        std::env::remove_var(ALLOW_HTTP_ENV);
    }

    #[test]
    fn oversize_body_is_refused_before_any_network() {
        // https 端点直接算启用，不需要动环境变量；端口 9 只在真发出去时才会被连。
        let cfg = ReportConfig {
            endpoint: Some("https://127.0.0.1:9/report".to_string()),
            token: "t".to_string(),
            name: String::new(),
        };
        assert!(cfg.is_enabled());
        let body = "x".repeat(MAX_BODY_BYTES + 1);
        let err = post_report(&cfg, &body).expect_err("超限必须本地拒发");
        assert!(err.contains("超过单份上限"), "错误文案不对：{err}");

        // 恰好等于上限：体积闸放行（之后失败的是连接，不是拒发）——证明闸门在 > 而非 >=。
        let at_limit = "x".repeat(MAX_BODY_BYTES);
        let err = post_report(&cfg, &at_limit).expect_err("端口 9 无监听，必然失败");
        assert!(
            !err.contains("超过单份上限"),
            "上限内的正文不应被体积闸拦：{err}"
        );
    }

    #[test]
    fn http_endpoint_needs_explicit_opt_in() {
        let _guard = env_lock();
        std::env::set_var(ALLOW_HTTP_ENV, "");
        let cfg = ReportConfig {
            endpoint: Some("http://127.0.0.1:8080/report".to_string()),
            token: "t".to_string(),
            name: String::new(),
        };
        assert!(!cfg.is_enabled(), "未放行时 http 端点必须关闭");

        std::env::set_var(ALLOW_HTTP_ENV, "1");
        assert!(cfg.is_enabled());

        // https 是常规路径，不受开关影响。
        std::env::set_var(ALLOW_HTTP_ENV, "");
        let https = ReportConfig {
            endpoint: Some("https://example.invalid/report".to_string()),
            token: "t".to_string(),
            name: String::new(),
        };
        assert!(https.is_enabled());
        // 空白 / 空端点一律关闭。
        assert!(!ReportConfig {
            endpoint: Some("https://a b/".to_string()),
            ..Default::default()
        }
        .is_enabled());
        assert!(!ReportConfig::default().is_enabled());
    }

    #[test]
    fn properties_file_parses_and_rejects_typos() {
        let dir = TempDir::new("report-props");
        let path = dir.write(
            "local.report.properties",
            "# 端点与令牌\nendpoint = https://report.example.com/report\ntoken= secret-1 \n\nname=eratw-desktop-report-9.txt\n",
        );
        let cfg = ReportConfig::from_properties(&path).expect("配置应解析成功");
        assert_eq!(
            cfg.endpoint.as_deref(),
            Some("https://report.example.com/report")
        );
        assert_eq!(cfg.token, "secret-1");
        assert_eq!(cfg.name, "eratw-desktop-report-9.txt");
        assert!(cfg.is_enabled());

        let typo = dir.write("bad.properties", "endpont=https://x/report\n");
        let err = ReportConfig::from_properties(&typo).expect_err("拼错键必须报错");
        assert!(err.contains("未知键"), "错误文案不对：{err}");

        let broken = dir.write("broken.properties", "endpoint\n");
        assert!(ReportConfig::from_properties(&broken).is_err());
        assert!(ReportConfig::from_properties(&dir.join("缺失.properties")).is_err());
    }

    #[test]
    fn report_name_defaults_to_epoch_shape() {
        let auto = ReportConfig::default().report_name();
        assert!(
            auto.starts_with("eratw-desktop-report-"),
            "缺省名形状不对：{auto}"
        );
        assert!(auto.ends_with(".txt"), "缺省名形状不对：{auto}");
        let digits = auto
            .trim_start_matches("eratw-desktop-report-")
            .trim_end_matches(".txt");
        assert!(
            digits.parse::<u128>().is_ok(),
            "缺省名里应是 epoch 毫秒：{auto}"
        );

        let named = ReportConfig {
            name: "  eratw-desktop-report-7.txt  ".to_string(),
            ..Default::default()
        };
        assert_eq!(named.report_name(), "eratw-desktop-report-7.txt");
    }

    #[test]
    fn desktop_report_layout_is_stable_and_truncates_backtrace() {
        let huge = "帧".repeat(12 * 1024); // 36 KiB，远超 8 KiB 上限
        let body = desktop_report(
            "panic",
            "index out of range",
            &huge,
            "wgpu: llvmpipe",
            "linux-x86_64",
        );
        assert!(body.starts_with(REPORT_FIRST_LINE));
        assert!(body.contains(&format!("版本: {}", env!("CARGO_PKG_VERSION"))));
        assert!(body.contains("OS: linux-x86_64"));
        assert!(body.contains("GPU: wgpu: llvmpipe"));
        assert!(body.contains("类型: panic"));
        assert!(body.contains("消息: index out of range"));
        assert!(body.contains("[backtrace 截断"));
        assert!(body.contains("时间戳: "));
        assert!(
            body.len() < BACKTRACE_LIMIT + 2048,
            "截断后正文仍过大：{} B",
            body.len()
        );

        // 截断点必须落在 char 边界（多字节字符不能被劈开）。
        let chinese = "帧".repeat(4000);
        let (head, cut) = truncate_utf8(&chinese, BACKTRACE_LIMIT);
        assert_eq!(head.len(), BACKTRACE_LIMIT / 3 * 3);
        assert_eq!(chinese.len() - head.len(), cut);
        assert!(chinese.is_char_boundary(head.len()));
    }

    #[test]
    fn from_env_reads_endpoint_and_token() {
        let _guard = env_lock();
        std::env::set_var("ERATW_REPORT_ENDPOINT", "https://report.example.com/report");
        std::env::set_var("ERATW_REPORT_TOKEN", "env-token");
        let cfg = ReportConfig::from_env();
        assert_eq!(
            cfg.endpoint.as_deref(),
            Some("https://report.example.com/report")
        );
        assert_eq!(cfg.token, "env-token");
        assert!(cfg.is_enabled());

        std::env::set_var("ERATW_REPORT_ENDPOINT", "   ");
        std::env::remove_var("ERATW_REPORT_TOKEN");
        let off = ReportConfig::from_env();
        assert!(off.endpoint.is_none(), "空白端点等同上报关闭");
        assert!(!off.is_enabled());

        std::env::remove_var("ERATW_REPORT_ENDPOINT");
    }

    #[test]
    fn loopback_detection_covers_ip_and_localhost() {
        assert!(is_loopback_endpoint("http://127.0.0.1:8080/report"));
        assert!(is_loopback_endpoint("https://localhost/report"));
        assert!(is_loopback_endpoint("http://[::1]:9000/x"));
        assert!(!is_loopback_endpoint("https://report.example.com/report"));
        assert!(!is_loopback_endpoint("https://10.0.0.2/report"));
    }
}

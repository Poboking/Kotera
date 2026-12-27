//! host-ffi 的语义面：错误码、参数校验、统计/几何前缀语义、输入事件透传。
//!
//! 全部经 `extern "C"` 入口调用（与 JNA/JNI 同一条路径），不碰 crate 内部实现。

use std::ffi::{c_void, CStr};
use std::ptr;

use kotera_host_ffi::*;

fn err_text(host: *const KoteraHost) -> String {
    unsafe { CStr::from_ptr(kotera_host_last_error(host)).to_string_lossy().into_owned() }
}

/// 建一个离屏宿主；建不出来就直接把 last_error 带出来报红。
fn offscreen(w: u32, h: u32) -> *mut KoteraHost {
    let desc = KoteraSurfaceDesc::offscreen(w, h);
    let host = unsafe { kotera_host_create(&desc) };
    assert!(!host.is_null(), "离屏宿主创建失败：{}", err_text(ptr::null()));
    host
}

unsafe extern "C" fn collect_input(user: *mut c_void, ev: *const KoteraInputEvent) {
    let sink = unsafe { &mut *(user as *mut Vec<KoteraInputEvent>) };
    sink.push(unsafe { *ev });
}

#[test]
fn submit_frame_bad_bytes_is_decode_and_success_clears_error() {
    let host = offscreen(8, 8);
    let garbage = [0xEEu8, 0x00, 0x11, 0x22, 0x33];
    assert_eq!(
        unsafe { kotera_host_submit_frame(host, garbage.as_ptr(), garbage.len()) },
        KOTERA_E_DECODE
    );
    let msg = err_text(host);
    assert!(msg.starts_with("KOTERA_E_DECODE"), "{msg}");
    assert!(msg.contains("FrameIR"), "错误文案没说清是帧解码：{msg}");

    // 「除 last_error 外的成功调用清空实例错误」。
    assert_eq!(unsafe { kotera_host_set_texture_policy(host, 0) }, KOTERA_OK);
    assert_eq!(unsafe { kotera_host_last_error_len(host) }, 0, "成功调用没清错误串");

    // 空帧字节也算解码失败（不许当成「零实例帧」）。
    assert_eq!(
        unsafe { kotera_host_submit_frame(host, garbage.as_ptr(), 0) },
        KOTERA_E_DECODE
    );
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn set_post_fx_validates_count_nan_and_null() {
    let host = offscreen(4, 4);
    let good = [0.0f32; 7];
    assert_eq!(unsafe { kotera_host_set_post_fx(host, good.as_ptr(), 7) }, KOTERA_OK);

    assert_eq!(
        unsafe { kotera_host_set_post_fx(host, good.as_ptr(), 6) },
        KOTERA_E_INVALID_ARG,
        "count 必须正好 7"
    );
    assert!(err_text(host).starts_with("KOTERA_E_INVALID_ARG"));

    let mut nan = [0.0f32; 7];
    nan[3] = f32::NAN;
    assert_eq!(unsafe { kotera_host_set_post_fx(host, nan.as_ptr(), 7) }, KOTERA_E_INVALID_ARG);

    let mut neg = [0.0f32; 7];
    neg[0] = -1.0;
    assert_eq!(unsafe { kotera_host_set_post_fx(host, neg.as_ptr(), 7) }, KOTERA_E_INVALID_ARG);

    assert_eq!(
        unsafe { kotera_host_set_post_fx(host, ptr::null(), 7) },
        KOTERA_E_INVALID_ARG
    );
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn texture_policy_accepts_0_to_4_and_rejects_5() {
    let host = offscreen(4, 4);
    for policy in 0..=4u32 {
        assert_eq!(
            unsafe { kotera_host_set_texture_policy(host, policy) },
            KOTERA_OK,
            "policy {policy} 应被接受"
        );
    }
    assert_eq!(unsafe { kotera_host_set_texture_policy(host, 5) }, KOTERA_E_INVALID_ARG);
    assert!(err_text(host).contains("0..=4"));
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn last_stats_reports_abi_and_respects_struct_size_prefix() {
    let host = offscreen(4, 4);
    let mut stats = KoteraFrameStats {
        struct_size: std::mem::size_of::<KoteraFrameStats>() as u32,
        ..Default::default()
    };
    assert_eq!(unsafe { kotera_host_last_stats(host, &mut stats) }, KOTERA_OK);
    assert_eq!(stats.abi_version, 0x0002_0000);
    assert_eq!(stats.struct_size as usize, std::mem::size_of::<KoteraFrameStats>());
    assert_eq!(stats.struct_size, 416);

    // 旧调用方声明 400 B 前缀：尾部 16 B 不得被写，新的文字效果字段保持 untouched。
    let mut legacy = KoteraFrameStats::default();
    unsafe {
        let bytes = std::slice::from_raw_parts_mut(
            (&mut legacy as *mut KoteraFrameStats).cast::<u8>(),
            std::mem::size_of::<KoteraFrameStats>(),
        );
        bytes.fill(0xAA);
        bytes[..4].copy_from_slice(&400u32.to_ne_bytes());
    }
    assert_eq!(unsafe { kotera_host_last_stats(host, &mut legacy) }, KOTERA_OK);
    let legacy_raw = unsafe {
        std::slice::from_raw_parts(
            (&legacy as *const KoteraFrameStats).cast::<u8>(),
            std::mem::size_of::<KoteraFrameStats>(),
        )
    };
    assert!(
        legacy_raw[400..].iter().all(|b| *b == 0xAA),
        "struct_size=400 时写了扩展尾部字节"
    );

    // 只声明前缀（16 B）：允许，且不许写到 16 B 之后。
    let mut probe = KoteraFrameStats::default();
    unsafe {
        let bytes = std::slice::from_raw_parts_mut(
            (&mut probe as *mut KoteraFrameStats).cast::<u8>(),
            std::mem::size_of::<KoteraFrameStats>(),
        );
        bytes.fill(0xAA);
        bytes[..4].copy_from_slice(&16u32.to_ne_bytes());
    }
    assert_eq!(unsafe { kotera_host_last_stats(host, &mut probe) }, KOTERA_OK);
    let raw = unsafe {
        std::slice::from_raw_parts((&probe as *const KoteraFrameStats).cast::<u8>(), 128)
    };
    assert!(
        raw[16..].iter().all(|b| *b == 0xAA),
        "struct_size=16 时越界写了尾部字节"
    );

    // 小于已知前缀（16）必须拒收。
    let mut tiny = KoteraFrameStats::default();
    tiny.struct_size = 8;
    assert_eq!(unsafe { kotera_host_last_stats(host, &mut tiny) }, KOTERA_E_INVALID_ARG);
    assert_eq!(
        unsafe { kotera_host_last_stats(host, ptr::null_mut()) },
        KOTERA_E_INVALID_ARG
    );
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn text_geometry_is_empty_before_any_frame() {
    let host = offscreen(4, 4);
    let mut written = 123u32;
    assert_eq!(
        unsafe { kotera_host_text_geometry(host, ptr::null_mut(), 0, &mut written) },
        KOTERA_OK
    );
    assert_eq!(written, 0, "无帧时写的 float 数必须是 0");

    let mut buf = [0f32; 5];
    let mut written = 99u32;
    assert_eq!(
        unsafe { kotera_host_text_geometry(host, buf.as_mut_ptr(), 5, &mut written) },
        KOTERA_OK
    );
    assert_eq!(written, 0);
    assert_eq!(unsafe { kotera_host_text_geometry(host, buf.as_mut_ptr(), 5, ptr::null_mut()) }, KOTERA_E_INVALID_ARG);
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn read_pixels_length_must_match_surface_and_resize_updates_it() {
    let host = offscreen(4, 4);
    let mut buf = vec![0u8; 4 * 4 * 4];
    assert_eq!(
        unsafe { kotera_host_read_pixels(host, buf.as_mut_ptr(), buf.len() - 1) },
        KOTERA_E_INVALID_ARG,
        "长度不等于 w*h*4 必须拒收"
    );
    assert_eq!(
        unsafe { kotera_host_read_pixels(host, buf.as_mut_ptr(), buf.len()) },
        KOTERA_OK
    );
    assert_eq!(unsafe { kotera_host_read_pixels(host, ptr::null_mut(), buf.len()) }, KOTERA_E_INVALID_ARG);

    // 改表面尺寸后判据跟着变。
    assert_eq!(unsafe { kotera_host_resize_surface(host, 8, 4) }, KOTERA_OK);
    assert_eq!(
        unsafe { kotera_host_read_pixels(host, buf.as_mut_ptr(), buf.len()) },
        KOTERA_E_INVALID_ARG
    );
    let mut wide = vec![0u8; 8 * 4 * 4];
    assert_eq!(
        unsafe { kotera_host_read_pixels(host, wide.as_mut_ptr(), wide.len()) },
        KOTERA_OK
    );
    assert_eq!(unsafe { kotera_host_resize_surface(host, 0, 4) }, KOTERA_E_INVALID_ARG);
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn request_capture_is_noop_on_offscreen_and_rejects_null() {
    let host = offscreen(4, 4);
    assert_eq!(unsafe { kotera_host_request_capture(host) }, KOTERA_OK);
    let mut buf = vec![0u8; 4 * 4 * 4];
    assert_eq!(
        unsafe { kotera_host_read_pixels(host, buf.as_mut_ptr(), buf.len()) },
        KOTERA_OK,
        "离屏读回不应依赖 capture 请求"
    );
    assert_eq!(
        unsafe { kotera_host_request_capture(ptr::null_mut()) },
        KOTERA_E_INVALID_HANDLE
    );
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn input_events_round_trip_through_callback() {
    let host = offscreen(4, 4);
    let mut seen: Vec<KoteraInputEvent> = Vec::new();
    let user = (&mut seen as *mut Vec<KoteraInputEvent>) as *mut c_void;
    assert_eq!(
        unsafe { kotera_host_set_input_callback(host, Some(collect_input), user) },
        KOTERA_OK
    );

    // 指针按下：kind/x/y/buttons 逐字段回来。
    let down = KoteraInputEvent::pointer_down(7.5, 9.25, 1);
    assert_eq!(down.struct_size as usize, std::mem::size_of::<KoteraInputEvent>());
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &down) }, KOTERA_OK);
    assert_eq!(seen.len(), 1);
    assert_eq!(seen[0].kind, KOTERA_INPUT_POINTER_DOWN);
    assert_eq!(seen[0].x, 7.5);
    assert_eq!(seen[0].y, 9.25);
    assert_eq!(seen[0].buttons, 1);

    // TEXT：UTF-8 原样（「中」3 字节，不保证 NUL 结尾）。
    let text = KoteraInputEvent::text_utf8("中");
    assert_eq!(text.text_len, 3);
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &text) }, KOTERA_OK);
    assert_eq!(seen.len(), 2);
    assert_eq!(seen[1].kind, KOTERA_INPUT_TEXT);
    assert_eq!(&seen[1].text[..3], "中".as_bytes());
    assert_eq!(seen[1].text[3], 0, "尾部不许被写脏");

    // 清除回调后 dispatch 是空操作（返回 0，不再回调）。
    assert_eq!(
        unsafe { kotera_host_set_input_callback(host, None, ptr::null_mut()) },
        KOTERA_OK
    );
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &down) }, KOTERA_OK);
    assert_eq!(seen.len(), 2, "回调清除后仍有事件送达");
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn dispatch_input_validates_prefix_kind_and_text_limit() {
    let host = offscreen(4, 4);

    assert_eq!(
        unsafe { kotera_host_dispatch_input(host, ptr::null()) },
        KOTERA_E_INVALID_ARG
    );

    // struct_size 小于已知前缀（16）。
    let mut short = KoteraInputEvent::default();
    short.struct_size = 12;
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &short) }, KOTERA_E_INVALID_ARG);

    // kind 越界。
    let mut bad_kind = KoteraInputEvent::default();
    bad_kind.kind = 10;
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &bad_kind) }, KOTERA_E_INVALID_ARG);

    // text_len > 32。
    let mut long_text = KoteraInputEvent::text_utf8("0123456789012345678901234567890123");
    assert_eq!(long_text.text_len, 32, "构造口应截到上限");
    long_text.text_len = 33;
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &long_text) }, KOTERA_E_LIMIT);
    assert!(err_text(host).starts_with("KOTERA_E_LIMIT"));

    // 短前缀（16 B）只带 kind/x/y：允许，尾巴归一成 0。
    let mut seen: Vec<KoteraInputEvent> = Vec::new();
    let user = (&mut seen as *mut Vec<KoteraInputEvent>) as *mut c_void;
    let full = KoteraInputEvent::text_utf8("ab");
    assert_eq!(
        unsafe { kotera_host_set_input_callback(host, Some(collect_input), user) },
        KOTERA_OK
    );
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &full) }, KOTERA_OK);
    let mut prefix = KoteraInputEvent {
        struct_size: 16,
        ..full
    };
    prefix.text_len = 0;
    assert_eq!(unsafe { kotera_host_dispatch_input(host, &prefix) }, KOTERA_OK);
    assert_eq!(seen.len(), 2);
    assert_eq!(seen[1].kind, KOTERA_INPUT_TEXT);
    assert_eq!(seen[1].text_len, 0, "短前缀不该带出 text_len");
    assert_eq!(seen[1].x, full.x);
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn register_font_with_bundled_saitamaar_is_non_negative() {
    // 历史坑：族名 id 是 32 位 FNV-1a 哈希，`Saitamaar` 的最高位为 1；原样回传就成了
    // 「成功返回负数」，与错误码共用符号位。v2 口径 = 返回 id & 0x7FFF_FFFF。
    let path = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/saitamaar-subset.ttf"
    );
    let ttf = std::fs::read(path).expect("读不到随包字体 render/src/main/resources/fonts/saitamaar-subset.ttf");
    let host = offscreen(8, 8);
    let family = b"Saitamaar";
    let id = unsafe {
        kotera_host_register_font(host, family.as_ptr(), family.len(), ttf.as_ptr(), ttf.len())
    };
    assert!(id >= 0, "注册 Saitamaar 返回 {id}（成功必须非负）");
    assert_eq!(unsafe { kotera_host_last_error_len(host) }, 0);
    // 低 31 位与帧内寻址用的族名 id 同源，只是符号位被抹掉。
    let wire = frame_ir::font_id("Saitamaar");
    assert_eq!(id as u32, wire & 0x7fff_ffff);
    unsafe { kotera_host_destroy(host) };
}

#[test]
fn upload_assets_and_ktx2_bad_payloads_are_decode_errors() {
    let host = offscreen(4, 4);
    let garbage = [0x00u8, 0x01, 0x02, 0x03, 0x04];
    let mut counts = [7u32; 3];
    assert_eq!(
        unsafe { kotera_host_upload_assets(host, garbage.as_ptr(), garbage.len(), counts.as_mut_ptr()) },
        KOTERA_E_DECODE
    );
    assert_eq!(counts, [7, 7, 7], "解码失败不许改计数");
    assert!(err_text(host).starts_with("KOTERA_E_DECODE"));

    // out_counts 可空。
    assert_eq!(
        unsafe { kotera_host_upload_assets(host, garbage.as_ptr(), garbage.len(), ptr::null_mut()) },
        KOTERA_E_DECODE
    );

    assert_eq!(
        unsafe { kotera_host_upload_ktx2(host, 42, 1, garbage.as_ptr(), garbage.len()) },
        KOTERA_E_DECODE
    );
    assert!(err_text(host).starts_with("KOTERA_E_DECODE"));
    assert_eq!(
        unsafe { kotera_host_upload_ktx2(host, 42, 1, ptr::null(), 0) },
        KOTERA_E_INVALID_ARG
    );

    // 字体：空字节与非法 UTF-8 family 都是参数错。
    let ttf = [0u8; 4];
    let family = b"kotera-gothic";
    assert_eq!(
        unsafe { kotera_host_register_font(host, family.as_ptr(), family.len(), ttf.as_ptr(), 0) },
        KOTERA_E_INVALID_ARG
    );
    let bad_family = [0xFFu8, 0xFE];
    assert_eq!(
        unsafe {
            kotera_host_register_font(host, bad_family.as_ptr(), bad_family.len(), ttf.as_ptr(), ttf.len())
        },
        KOTERA_E_INVALID_ARG
    );
    unsafe { kotera_host_destroy(host) };
}
#[test]
fn last_probe_validates_prefix_and_is_zero_when_disabled() {
    // 无效句柄优先于输出指针判空。
    assert_eq!(
        unsafe { kotera_host_last_probe(ptr::null_mut(), ptr::null_mut()) },
        KOTERA_E_INVALID_HANDLE
    );
    let host = offscreen(8, 8);
    assert_eq!(
        unsafe { kotera_host_last_probe(host, ptr::null_mut()) },
        KOTERA_E_INVALID_ARG
    );
    let mut tiny = KoteraHostProbe {
        struct_size: 8,
        ..Default::default()
    };
    assert_eq!(
        unsafe { kotera_host_last_probe(host, &mut tiny) },
        KOTERA_E_INVALID_ARG
    );

    let mut probe = KoteraHostProbe {
        struct_size: std::mem::size_of::<KoteraHostProbe>() as u32,
        ..Default::default()
    };
    assert_eq!(
        unsafe { kotera_host_last_probe(host, &mut probe) },
        KOTERA_OK
    );
    assert_eq!(
        probe.struct_size as usize,
        std::mem::size_of::<KoteraHostProbe>()
    );
    assert_eq!(probe.abi_version, KOTERA_HOST_ABI_VERSION);
    if std::env::var_os("KOTERA_WGPU_PROBE").is_none() {
        assert_eq!(
            (probe.decode_ns, probe.submit_ns, probe.total_ns, probe.capture_ns),
            (0, 0, 0, 0),
            "未开启探针时必须全 0"
        );
    }

    // 小前缀（16 B）只回填 struct_size/abi_version，不越界写。
    let mut prefix = KoteraHostProbe {
        struct_size: 16,
        ..Default::default()
    };
    assert_eq!(
        unsafe { kotera_host_last_probe(host, &mut prefix) },
        KOTERA_OK
    );
    assert_eq!(prefix.struct_size as usize, std::mem::size_of::<KoteraHostProbe>());
    assert_eq!(prefix.abi_version, KOTERA_HOST_ABI_VERSION);
    assert_eq!(prefix.decode_ns, 0);
    unsafe { kotera_host_destroy(host) };
}

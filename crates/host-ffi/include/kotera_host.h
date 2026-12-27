/*
 * kotera_host.h —— kotera 渲染宿主的唯一跨平台 C ABI（C11）。
 *
 * 实现 crate：kotera-android/crates/host-ffi（lib 名 kotera_host_ffi，产物 cdylib / rlib / staticlib）。
 * 桌面 JNA、Android JNI、iOS cinterop、鸿蒙 N-API 都只经这组符号调宿主。
 *
 * 帧内容语义不在本 ABI 里：帧仍是 FrameIR v4 字节流，宿主只解码不解释。
 * 本头文件不依赖任何非标准头（只用 stdint.h / stddef.h），可直接以
 * `cc -std=c11 -I include` 独立编译。
 *
 * 版本纪律：
 *   - major 变更 = 破坏性（布局/语义都可能变），调用方须比对 @ref KOTERA_HOST_ABI_MAJOR。
 *   - minor 只增不改布局；带 struct_size 的结构由调用方填自身 sizeof。
 *   - struct_size 小于「已知前缀」返回 KOTERA_E_INVALID_ARG；更大的尾字节忽略。
 */

#ifndef KOTERA_HOST_H
#define KOTERA_HOST_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define KOTERA_HOST_ABI_MAJOR 2u
#define KOTERA_HOST_ABI_MINOR 0u
/* (major << 16) | minor —— kotera_host_abi_version() 的返回值。 */
#define KOTERA_HOST_ABI_VERSION 0x00020000u
/* 一个 TEXT 事件内联的 UTF-8 字节上限（不含 NUL）。 */
#define KOTERA_INPUT_TEXT_CAP 32u

/* ------------------------------------------------------------------------- */
/* 返回码（int32_t；成功 0，其余为负）                                        */
/* ------------------------------------------------------------------------- */

enum KoteraStatus {
  KOTERA_OK = 0,
  KOTERA_E_INVALID_ARG = -1,
  KOTERA_E_INVALID_HANDLE = -2,
  /* FrameIR / 字体 / 资源带 / KTX2 解码失败。 */
  KOTERA_E_DECODE = -3,
  /* Rust unwind 已被 catch_unwind 捕获。 */
  KOTERA_E_PANIC = -4,
  /* 该平台或表面不支持（如 Android surface 的 read_pixels）。 */
  KOTERA_E_UNSUPPORTED = -5,
  /* surface 创建或尺寸失败（含读回尺寸与表面不一致）。 */
  KOTERA_E_SURFACE = -6,
  KOTERA_E_BUSY = -7,
  /* 容量/长度上限（text_len > KOTERA_INPUT_TEXT_CAP、几何缓冲不足）。 */
  KOTERA_E_LIMIT = -8
};

/* ------------------------------------------------------------------------- */
/* 表面                                                                       */
/* ------------------------------------------------------------------------- */

enum KoteraSurfaceKind {
  KOTERA_SURFACE_OFFSCREEN = 0,
  KOTERA_SURFACE_WIN32 = 1,
  KOTERA_SURFACE_ANDROID_NATIVE_WINDOW = 2,
  KOTERA_SURFACE_METAL_LAYER = 3,        /* 预留 iOS */
  KOTERA_SURFACE_OHOS_NATIVE_WINDOW = 4, /* 预留鸿蒙 */
  KOTERA_SURFACE_X11 = 5,
  KOTERA_SURFACE_WAYLAND = 6
};

typedef struct KoteraSurfaceDesc {
  uint32_t struct_size; /* sizeof(KoteraSurfaceDesc) */
  uint32_t abi_version; /* KOTERA_HOST_ABI_VERSION */
  uint32_t kind;        /* KoteraSurfaceKind */
  uint32_t reserved;
  uint32_t width_px;  /* 所有 kind 均须 > 0；窗口档只作初始尺寸 */
  uint32_t height_px;
  float scale;      /* dpi/96；未知填 1.0f；当前仅诊断，不参与 FrameIR v4 布局 */
  void *window;     /* WIN32=HWND; ANDROID=ANativeWindow*; METAL_LAYER=CAMetalLayer*; OHOS=OHNativeWindow* */
  void *display;    /* WIN32=HINSTANCE; 其余平台按需，可 NULL */
} KoteraSurfaceDesc;

/* ------------------------------------------------------------------------- */
/* 输入                                                                       */
/* ------------------------------------------------------------------------- */

enum KoteraInputKind {
  KOTERA_INPUT_POINTER_MOVE = 0,
  KOTERA_INPUT_POINTER_DOWN = 1,
  KOTERA_INPUT_POINTER_UP = 2,
  KOTERA_INPUT_POINTER_CANCEL = 3,
  KOTERA_INPUT_WHEEL = 4,
  KOTERA_INPUT_KEY_DOWN = 5,
  KOTERA_INPUT_KEY_UP = 6,
  KOTERA_INPUT_TEXT = 7,
  KOTERA_INPUT_FOCUS = 8,
  KOTERA_INPUT_BACK = 9
};

/* KEY_* 只用于非文本键与快捷键；字符输入一律走 KOTERA_INPUT_TEXT（UTF-8）。 */
enum KoteraKey {
  KOTERA_KEY_UNKNOWN = 0,
  KOTERA_KEY_BACK = 1,
  KOTERA_KEY_ENTER = 2,
  KOTERA_KEY_ESCAPE = 3,
  KOTERA_KEY_TAB = 4,
  KOTERA_KEY_SPACE = 5,
  KOTERA_KEY_BACKSPACE = 6,
  KOTERA_KEY_DELETE = 7,
  KOTERA_KEY_UP = 8,
  KOTERA_KEY_DOWN = 9,
  KOTERA_KEY_LEFT = 10,
  KOTERA_KEY_RIGHT = 11,
  KOTERA_KEY_HOME = 12,
  KOTERA_KEY_END = 13,
  KOTERA_KEY_PAGE_UP = 14,
  KOTERA_KEY_PAGE_DOWN = 15,
  KOTERA_KEY_INSERT = 16,
  KOTERA_KEY_F1 = 17 /* F1..F12 = 17..28 */
};

/* buttons: bit0=左, bit1=右, bit2=中; modifiers: bit0=shift, bit1=ctrl, bit2=alt, bit3=meta */
typedef struct KoteraInputEvent {
  uint32_t struct_size; /* sizeof(KoteraInputEvent) */
  uint32_t kind;        /* KoteraInputKind */
  float x;              /* 画布逻辑坐标（px）；POINTER_* / WHEEL 有效 */
  float y;
  float delta_x; /* WHEEL 滚动量（逻辑像素；正=右/下） */
  float delta_y;
  uint32_t buttons;
  uint32_t modifiers;
  uint32_t keycode; /* KoteraKey；KEY_DOWN / KEY_UP / BACK 有效 */
  uint32_t focused; /* FOCUS: 1=获得焦点, 0=失焦 */
  uint32_t text_len; /* TEXT: text 内 UTF-8 字节数（<= 32，不含 NUL） */
  uint8_t text[32];  /* TEXT: UTF-8，不保证 NUL 结尾 */
} KoteraInputEvent;

typedef struct KoteraHost KoteraHost;

/* 在 kotera_host_dispatch_input 的调用线程同步执行，期间不持宿主内部锁；
 * 回调内再调 host API 是允许的（新的调用点自己抢锁）。 */
typedef void (*KoteraInputCallback)(void *user, const KoteraInputEvent *ev);

/* ------------------------------------------------------------------------- */
/* 帧读数                                                                     */
/* ------------------------------------------------------------------------- */

#define KOTERA_MISSING_TEXTURE_IDS_CAP 32u

typedef struct KoteraFrameStats {
  uint32_t struct_size;
  uint32_t abi_version;
  uint64_t instances;
  uint64_t draw_calls;
  uint64_t instance_bytes;
  uint64_t cpu_prepare_us;
  uint64_t gpu_frame_us;
  uint64_t glyph_uploads;
  uint64_t atlas_fill_bits; /* round(atlas_fill * 10000) */
  uint64_t image_bytes;
  uint64_t image_base_bytes;
  uint64_t image_peak_bytes;
  uint64_t image_fallbacks;
  uint64_t fmt_rgba8;
  uint64_t fmt_etc2;
  uint64_t fmt_astc;
  uint64_t fmt_bc7;
  /* 上传淘汰回执（v2 追加尾巴；旧调用方按前缀 struct_size 读仍然兼容）：本帧 touch 失败的
   * 独立纹理 id，去重、按首次出现序；前 missing_texture_count 项有效，溢出时截断位 = 1。 */
  uint64_t missing_texture_count;
  uint64_t missing_texture_ids[KOTERA_MISSING_TEXTURE_IDS_CAP];
  uint64_t missing_texture_ids_truncated;
  /* 文字效果读数（v2 尾部追加；按前缀 struct_size 读取的旧调用方仍兼容）。
   * effect_runs = 带效果字段的文本 run 数；effect_fallbacks = 真实退化的效果次数
   * （半径超限截断、掩码零尺寸、效果图集耗尽被跳过），正常效果不计入。 */
  uint64_t effect_runs;
  uint64_t effect_fallbacks;
} KoteraFrameStats;

/* 帧内分段探针（纳秒；环境变量 KOTERA_WGPU_PROBE=1 开启，默认关/全 0）。
 * 前 4 项 = host-ffi 边界，后 10 项 = canvas 帧内。 */
typedef struct KoteraHostProbe {
  uint32_t struct_size;
  uint32_t abi_version;
  uint64_t decode_ns;          /* Frame::decode */
  uint64_t lock_ns;            /* 取宿主互斥锁 */
  uint64_t submit_ns;          /* canvas.submit 整体 */
  uint64_t total_ns;           /* kotera_host_submit_frame 全程 */
  uint64_t upload_ns;          /* 帧首 + 图集/纹理上传 + 预算淘汰 */
  uint64_t build_ns;           /* 实例化 + 实例缓冲 + 相机 */
  uint64_t target_ns;          /* 目标获取 */
  uint64_t render_ns;          /* 渲染编码 + queue.submit */
  uint64_t present_ns;         /* queue.present */
  uint64_t capture_ns;         /* grab_target 整体 */
  uint64_t capture_copy_ns;    /* 读回：缓冲 + 编码 + submit */
  uint64_t capture_wait_ns;    /* 读回：map + poll(Wait) + recv */
  uint64_t capture_swizzle_ns; /* 读回：行拷贝 + BGRA→RGBA */
  uint64_t gpu_wait_ns;        /* finish_frame 的 poll(Wait)（submit_and_wait） */
} KoteraHostProbe;

/* ------------------------------------------------------------------------- */
/* 版本                                                                       */
/* ------------------------------------------------------------------------- */

/* (major << 16) | minor；当前 0x00020000。 */
uint32_t kotera_host_abi_version(void);
/* "2.0"（静态字节，NUL 结尾，不需释放）。 */
const char *kotera_host_abi_version_string(void);

/* ------------------------------------------------------------------------- */
/* 生命周期                                                                   */
/* ------------------------------------------------------------------------- */

/* 失败返回 NULL，原因取 kotera_host_last_error(NULL)（线程局部）。
 * 成功时 window 的所有权移交宿主（ANativeWindow* 由 destroy 时 release；WIN32 的
 * HWND / HINSTANCE 不转移所有权）；创建失败仍归 adapter 释放。
 * 未知 kind 返回 NULL 并在 last_error(NULL) 里带 KOTERA_E_UNSUPPORTED。 */
KoteraHost *kotera_host_create(const KoteraSurfaceDesc *desc);
/* NULL 空操作；同句柄二次 destroy 为 UB。 */
void kotera_host_destroy(KoteraHost *host);

/* 实例错误按 host 存储；host == NULL 读线程局部的创建/静态错误。
 * 返回指针在下一次同 host（或同线程）调用前有效，不释放；UTF-8、NUL 结尾。 */
const char *kotera_host_last_error(const KoteraHost *host);
/* 最近一次错误的字节长度（不含 NUL）。0 = 无错误。 */
uint32_t kotera_host_last_error_len(const KoteraHost *host);

/* ------------------------------------------------------------------------- */
/* 资源                                                                       */
/* ------------------------------------------------------------------------- */

/* 成功返回非负 id（= 族名哈希的低 31 位，只作成功判据/不透明标识）；失败返回 KoteraStatus 负码。
 * 帧内寻址用的字体 id 由族名派生（frame-ir 的 FNV-1a 32），不经本入口回传。 */
int32_t kotera_host_register_font(KoteraHost *host, const uint8_t *family, size_t family_len,
                                const uint8_t *ttf, size_t ttf_len);
/* 加载期一次性投递资源带；out_counts 可空，否则回填 [uploaded, skipped, rejected]。 */
int32_t kotera_host_upload_assets(KoteraHost *host, const uint8_t *bundle, size_t len,
                                uint32_t out_counts[3]);
/* 带外 KTX2；同 generation 幂等。 */
int32_t kotera_host_upload_ktx2(KoteraHost *host, uint64_t handle, uint32_t generation,
                              const uint8_t *ktx2, size_t len);

/* ------------------------------------------------------------------------- */
/* 会话级参数                                                                 */
/* ------------------------------------------------------------------------- */

/* 0=AUTO, 1=RGBA8, 2=BC7, 3=ETC2_RGBA8, 4=ASTC_4X4；越界返回 KOTERA_E_INVALID_ARG。 */
int32_t kotera_host_set_texture_policy(KoteraHost *host, uint32_t policy);
/* count 必须为 7；任一值 NaN 或负数返回 KOTERA_E_INVALID_ARG。 */
int32_t kotera_host_set_post_fx(KoteraHost *host, const float *values, size_t count);

/* ------------------------------------------------------------------------- */
/* 帧                                                                         */
/* ------------------------------------------------------------------------- */

/* 解码后可提交即返回 0，不等 GPU 完成；解码失败返回 KOTERA_E_DECODE。
 * 默认不抓帧/不做 GPU 回读；需要截图时先调用 kotera_host_request_capture。 */
int32_t kotera_host_submit_frame(KoteraHost *host, const uint8_t *frame_ir, size_t len);
/* 请求在下次 submit 时抓取一帧 Win32 surface 上屏帧供 read_pixels 读取（一次有效）。
 * 未请求时 submit 不做回读。离屏宿主无需调用（read_pixels 直接读离屏目标）；
 * Android 返回 KOTERA_E_UNSUPPORTED；host 为空返回 KOTERA_E_INVALID_HANDLE。 */
int32_t kotera_host_request_capture(KoteraHost *host);
/* out_len 必须等于当前表面 width*height*4；Android surface 返回 KOTERA_E_UNSUPPORTED。
 * Win32 返回最近一次显式请求所抓的帧；未请求或已取走时返回 KOTERA_E_SURFACE。 */
int32_t kotera_host_read_pixels(KoteraHost *host, uint8_t *out, size_t out_len);
/* CAP-00 诊断（生产每帧路径不调用）：
 * presented_source_size 写回 presenter 源纹理尺寸（尚未提交过帧返回 KOTERA_E_SURFACE）；
 * read_presented_source_rgba 显式回读该源纹理为紧凑 RGBA8（out_len 必须等于 w*h*4），
 * Android surface 档同样可用（读离屏源纹理，不依赖交换链后缓冲），调用做一次 GPU 同步等待。 */
int32_t kotera_host_presented_source_size(KoteraHost *host, uint32_t *out_w, uint32_t *out_h);
int32_t kotera_host_read_presented_source_rgba(KoteraHost *host, uint8_t *out, size_t out_len);
/* 只改表面像素尺寸；画布逻辑尺寸的唯一来源是 FrameIR 帧头。 */
int32_t kotera_host_resize_surface(KoteraHost *host, uint32_t width, uint32_t height);

/* ------------------------------------------------------------------------- */
/* 输入                                                                       */
/* ------------------------------------------------------------------------- */

/* cb == NULL 清除回调（此后 dispatch_input 是空操作并返回 0），user 原样透传。 */
int32_t kotera_host_set_input_callback(KoteraHost *host, KoteraInputCallback cb, void *user);
/* ev == NULL 或 struct_size 小于已知前缀返回 KOTERA_E_INVALID_ARG；
 * kind 越界返回 KOTERA_E_INVALID_ARG；text_len > KOTERA_INPUT_TEXT_CAP 返回 KOTERA_E_LIMIT。 */
int32_t kotera_host_dispatch_input(KoteraHost *host, const KoteraInputEvent *ev);

/* ------------------------------------------------------------------------- */
/* 读数                                                                       */
/* ------------------------------------------------------------------------- */

/* out->struct_size 声明调用方结构体大小（>= 16）；写回 min(struct_size, sizeof)。 */
int32_t kotera_host_last_stats(KoteraHost *host, KoteraFrameStats *out);
/* 最近一次 submit_frame 的分段探针（纳秒）。out->struct_size 须 >= 16；只写已知前缀。
 * KOTERA_WGPU_PROBE 未开启时字段全 0（struct_size/abi_version 仍回填）。 */
int32_t kotera_host_last_probe(KoteraHost *host, KoteraHostProbe *out);
/* 每个文本 run 5 个 float：runIndex, x0, y0, x1, y1。
 * 容量不足写所需 float 数并返回 KOTERA_E_LIMIT；无帧时写 0 并返回 0。 */
int32_t kotera_host_text_geometry(KoteraHost *host, float *out, uint32_t out_capacity,
                                uint32_t *out_floats_written);
/* 后端 / 适配器 / 驱动名；无效 host 返回 NULL。 */
const char *kotera_host_adapter_summary(const KoteraHost *host);

/* ------------------------------------------------------------------------- */
/* 布局自检（与 Rust 侧 offset_of 断言同值；漂移即编译期报错）                 */
/* ------------------------------------------------------------------------- */

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
#define KOTERA_STATIC_ASSERT(cond, msg) _Static_assert(cond, msg)
#elif defined(__cplusplus) && __cplusplus >= 201103L
#define KOTERA_STATIC_ASSERT(cond, msg) static_assert(cond, msg)
#else
#define KOTERA_STATIC_ASSERT(cond, msg) /* 无编译期断言：仍需运行期自检 */
#endif

KOTERA_STATIC_ASSERT(sizeof(KoteraSurfaceDesc) == 48, "KoteraSurfaceDesc 大小漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraSurfaceDesc, abi_version) == 4, "KoteraSurfaceDesc.abi_version 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraSurfaceDesc, kind) == 8, "KoteraSurfaceDesc.kind 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraSurfaceDesc, width_px) == 16, "KoteraSurfaceDesc.width_px 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraSurfaceDesc, scale) == 24, "KoteraSurfaceDesc.scale 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraSurfaceDesc, window) == 32, "KoteraSurfaceDesc.window 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraSurfaceDesc, display) == 40, "KoteraSurfaceDesc.display 偏移漂移");

KOTERA_STATIC_ASSERT(sizeof(KoteraInputEvent) == 76, "KoteraInputEvent 大小漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, kind) == 4, "KoteraInputEvent.kind 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, x) == 8, "KoteraInputEvent.x 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, delta_x) == 16, "KoteraInputEvent.delta_x 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, buttons) == 24, "KoteraInputEvent.buttons 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, keycode) == 32, "KoteraInputEvent.keycode 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, focused) == 36, "KoteraInputEvent.focused 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, text_len) == 40, "KoteraInputEvent.text_len 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraInputEvent, text) == 44, "KoteraInputEvent.text 偏移漂移");

KOTERA_STATIC_ASSERT(sizeof(KoteraFrameStats) == 416, "KoteraFrameStats 大小漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, instances) == 8, "KoteraFrameStats.instances 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, atlas_fill_bits) == 56, "KoteraFrameStats.atlas_fill_bits 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, fmt_bc7) == 120, "KoteraFrameStats.fmt_bc7 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, missing_texture_count) == 128, "KoteraFrameStats.missing_texture_count 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, missing_texture_ids) == 136, "KoteraFrameStats.missing_texture_ids 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, missing_texture_ids_truncated) == 392, "KoteraFrameStats.missing_texture_ids_truncated 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, effect_runs) == 400, "KoteraFrameStats.effect_runs 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraFrameStats, effect_fallbacks) == 408, "KoteraFrameStats.effect_fallbacks 偏移漂移");

KOTERA_STATIC_ASSERT(sizeof(KoteraHostProbe) == 120, "KoteraHostProbe 大小漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraHostProbe, decode_ns) == 8, "KoteraHostProbe.decode_ns 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraHostProbe, total_ns) == 32, "KoteraHostProbe.total_ns 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraHostProbe, capture_wait_ns) == 96, "KoteraHostProbe.capture_wait_ns 偏移漂移");
KOTERA_STATIC_ASSERT(offsetof(KoteraHostProbe, gpu_wait_ns) == 112, "KoteraHostProbe.gpu_wait_ns 偏移漂移");

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* KOTERA_HOST_H */

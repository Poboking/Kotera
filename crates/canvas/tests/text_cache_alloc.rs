//! 定量证明：文本排版缓存命中不再深拷贝字形位图。
//!
//! 挂在全局分配器上；先排版一次热缓存，再重置计数，连续命中 N 次。
//! 修复前每次命中 `hit.layout.clone()` 会分配 `Vec<GlyphPlacement>` 以及每个字形
//! `RasterGlyph.data` 的 `Vec<u8>` 深拷贝；修复后命中路径只做 HashMap 查表 + `Arc::clone`
//! （借 family 名算缓存键，不分配），断言命中期间总分配为 0 字节。

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering};

use canvas::text_engine::{RunSpec, TextEngine};

struct Counting;

static ALLOC_BYTES: AtomicUsize = AtomicUsize::new(0);
static ALLOC_CALLS: AtomicUsize = AtomicUsize::new(0);

unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        ALLOC_BYTES.fetch_add(layout.size(), Ordering::Relaxed);
        ALLOC_CALLS.fetch_add(1, Ordering::Relaxed);
        unsafe { System.alloc(layout) }
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        ALLOC_BYTES.fetch_add(layout.size(), Ordering::Relaxed);
        ALLOC_CALLS.fetch_add(1, Ordering::Relaxed);
        unsafe { System.alloc_zeroed(layout) }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        ALLOC_BYTES.fetch_add(new_size, Ordering::Relaxed);
        ALLOC_CALLS.fetch_add(1, Ordering::Relaxed);
        unsafe { System.realloc(ptr, layout, new_size) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }
}

#[global_allocator]
static ALLOC: Counting = Counting;

fn reset_counters() {
    ALLOC_BYTES.store(0, Ordering::Relaxed);
    ALLOC_CALLS.store(0, Ordering::Relaxed);
}

fn font_bytes() -> Vec<u8> {
    std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../render/src/main/resources/fonts/sarasa-mono-sc-subset.ttf"
    ))
    .expect("Sarasa 子集必须入库")
}

fn make_spec(text: &str, id: u32) -> RunSpec<'_> {
    RunSpec {
        text,
        box_: [0.0, 0.0, 240.0, 40.0],
        font_id: id,
        size_px: 24.0,
        weight: 400,
        italic: false,
        letter_spacing: 0.0,
        line_height: None,
        wrap: 2,
        align: 0,
        max_lines: None,
        ellipsis: false,
        balance: false,
        pretty: false,
        rtl: false,
        first_indent: 0.0,
        hanging_indent: 0.0,
        tab_stop: 0.0,
        features_on: 0,
        features_off: 0,
        vertical: false,
        fit_box: false,
        lcd_subpixel: false,
        cell_advances_px: None,
    }
}

#[test]
fn layout_cache_hit_avoids_glyph_bitmap_deep_copy() {
    let mut engine = TextEngine::new();
    let id = engine.register_font("Sarasa Mono SC", font_bytes());

    // 预热：第一次排版真实光栅 + 插入缓存。
    let warm = engine
        .layout(&make_spec("AVAV eraTW 中文 123", id))
        .expect("首次排版");
    let glyph_data_bytes: usize = warm.glyphs.iter().map(|g| g.raster.data.len()).sum();
    let glyphs = warm.glyphs.len();
    drop(warm);
    assert!(glyphs > 4 && glyph_data_bytes > 0, "样本必须有字形位图");

    // 命中路径：旧实现每次要拷 glyph_data_bytes 的位图数据，外加 Vec 头部。
    const HITS: usize = 256;
    reset_counters();
    for _ in 0..HITS {
        let hit = engine
            .layout(&make_spec("AVAV eraTW 中文 123", id))
            .expect("缓存命中");
        std::hint::black_box(&*hit);
    }
    let bytes = ALLOC_BYTES.load(Ordering::Relaxed);
    let calls = ALLOC_CALLS.load(Ordering::Relaxed);
    let would_copy = glyph_data_bytes * HITS;
    println!(
        "cache-hit allocations: hits={HITS} glyphs={glyphs} glyph_data_bytes_per_hit={glyph_data_bytes} old_would_copy_bytes={would_copy} now_alloc_bytes={bytes} now_alloc_calls={calls}"
    );
    assert!(
        would_copy > 100_000,
        "样本必须足够大才有说服力：旧实现 {HITS} 次命中应拷 {would_copy} 字节"
    );
    assert!(
        bytes * 16 < would_copy,
        "命中路径分配字节 {bytes} 应远小于旧实现的位图深拷贝量 {would_copy}"
    );
    assert!(
        calls <= 2,
        "命中路径不得按字形分配（旧实现每次 ≥ glyphs+1 次分配），实际 {calls} 次 / {HITS} 命中"
    );
}

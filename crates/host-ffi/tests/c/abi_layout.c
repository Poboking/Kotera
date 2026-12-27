/*
 * kotera_host.h 的 C11 独立自检：只包含头文件本身的静态断言 + 运行期 sizeof/offsetof。
 *
 * 编译（工程根 = kotera-android/crates/host-ffi）：
 *   cc -std=c11 -Wall -Wextra -Werror -pedantic -I include -c tests/c/abi_layout.c
 *   cc -std=c11 -Wall -Wextra -Werror -pedantic -I include tests/c/abi_layout.c -o abi_layout
 *   ./abi_layout
 *
 * 它不链接 kotera_host_ffi：只证明「头文件可独立编译 + 布局与 Rust 侧一致」。
 * 运行期读数与 Rust `src/abi.rs` 的 offset_of 断言、以及 tests/abi_layout.rs 同值。
 */

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

#include "kotera_host.h"

static int failures = 0;

static void check_int(const char *what, long got, long want) {
  if (got != want) {
    printf("FAIL %s: got %ld want %ld\n", what, got, want);
    failures++;
  }
}

static void check_size(const char *what, size_t got, size_t want) {
  if (got != want) {
    printf("FAIL %s: got %zu want %zu\n", what, got, want);
    failures++;
  }
}

int main(void) {
  /* 版本常量：major 是破坏性位，minor 只增不改布局。 */
  check_int("KOTERA_HOST_ABI_MAJOR", (long)KOTERA_HOST_ABI_MAJOR, 2);
  check_int("KOTERA_HOST_ABI_MINOR", (long)KOTERA_HOST_ABI_MINOR, 0);
  check_int("KOTERA_HOST_ABI_VERSION", (long)KOTERA_HOST_ABI_VERSION, 0x00020000);
  check_int("KOTERA_INPUT_TEXT_CAP", (long)KOTERA_INPUT_TEXT_CAP, 32);

  /* 错误码取值（int32_t 语义，成功 0，其余负）。 */
  check_int("KOTERA_OK", (long)KOTERA_OK, 0);
  check_int("KOTERA_E_INVALID_ARG", (long)KOTERA_E_INVALID_ARG, -1);
  check_int("KOTERA_E_INVALID_HANDLE", (long)KOTERA_E_INVALID_HANDLE, -2);
  check_int("KOTERA_E_DECODE", (long)KOTERA_E_DECODE, -3);
  check_int("KOTERA_E_PANIC", (long)KOTERA_E_PANIC, -4);
  check_int("KOTERA_E_UNSUPPORTED", (long)KOTERA_E_UNSUPPORTED, -5);
  check_int("KOTERA_E_SURFACE", (long)KOTERA_E_SURFACE, -6);
  check_int("KOTERA_E_LIMIT", (long)KOTERA_E_LIMIT, -8);

  /* KoteraSurfaceDesc：48 B，指针字段在 32/40（8 B 对齐）。 */
  check_size("sizeof(KoteraSurfaceDesc)", sizeof(KoteraSurfaceDesc), 48);
  check_size("offsetof(struct_size)", offsetof(KoteraSurfaceDesc, struct_size), 0);
  check_size("offsetof(abi_version)", offsetof(KoteraSurfaceDesc, abi_version), 4);
  check_size("offsetof(kind)", offsetof(KoteraSurfaceDesc, kind), 8);
  check_size("offsetof(width_px)", offsetof(KoteraSurfaceDesc, width_px), 16);
  check_size("offsetof(height_px)", offsetof(KoteraSurfaceDesc, height_px), 20);
  check_size("offsetof(scale)", offsetof(KoteraSurfaceDesc, scale), 24);
  check_size("offsetof(window)", offsetof(KoteraSurfaceDesc, window), 32);
  check_size("offsetof(display)", offsetof(KoteraSurfaceDesc, display), 40);

  /* KoteraInputEvent：76 B，text 在 44（4 B 对齐）。 */
  check_size("sizeof(KoteraInputEvent)", sizeof(KoteraInputEvent), 76);
  check_size("offsetof(kind)", offsetof(KoteraInputEvent, kind), 4);
  check_size("offsetof(x)", offsetof(KoteraInputEvent, x), 8);
  check_size("offsetof(y)", offsetof(KoteraInputEvent, y), 12);
  check_size("offsetof(delta_x)", offsetof(KoteraInputEvent, delta_x), 16);
  check_size("offsetof(delta_y)", offsetof(KoteraInputEvent, delta_y), 20);
  check_size("offsetof(buttons)", offsetof(KoteraInputEvent, buttons), 24);
  check_size("offsetof(modifiers)", offsetof(KoteraInputEvent, modifiers), 28);
  check_size("offsetof(keycode)", offsetof(KoteraInputEvent, keycode), 32);
  check_size("offsetof(focused)", offsetof(KoteraInputEvent, focused), 36);
  check_size("offsetof(text_len)", offsetof(KoteraInputEvent, text_len), 40);
  check_size("offsetof(text)", offsetof(KoteraInputEvent, text), 44);

  /* KoteraFrameStats：128 B 旧前缀 + 淘汰回执 272 B + 文字效果尾部 16 B = 416 B。 */
  check_size("sizeof(KoteraFrameStats)", sizeof(KoteraFrameStats), 416);
  check_size("offsetof(instances)", offsetof(KoteraFrameStats, instances), 8);
  check_size("offsetof(draw_calls)", offsetof(KoteraFrameStats, draw_calls), 16);
  check_size("offsetof(atlas_fill_bits)", offsetof(KoteraFrameStats, atlas_fill_bits), 56);
  check_size("offsetof(image_fallbacks)", offsetof(KoteraFrameStats, image_fallbacks), 88);
  check_size("offsetof(fmt_bc7)", offsetof(KoteraFrameStats, fmt_bc7), 120);
  check_size("offsetof(missing_texture_count)", offsetof(KoteraFrameStats, missing_texture_count), 128);
  check_size("offsetof(missing_texture_ids)", offsetof(KoteraFrameStats, missing_texture_ids), 136);
  check_size("offsetof(missing_texture_ids_truncated)", offsetof(KoteraFrameStats, missing_texture_ids_truncated), 392);
  check_size("offsetof(effect_runs)", offsetof(KoteraFrameStats, effect_runs), 400);
  check_size("offsetof(effect_fallbacks)", offsetof(KoteraFrameStats, effect_fallbacks), 408);

  if (failures != 0) {
    printf("abi_layout: %d 项不一致\n", failures);
    return 1;
  }
  printf("abi_layout: OK（ABI 2.0 / SurfaceDesc 48 / InputEvent 76 / FrameStats 416）\n");
  return 0;
}

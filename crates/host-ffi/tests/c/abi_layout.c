/*
 * eratw_host.h 的 C11 独立自检：只包含头文件本身的静态断言 + 运行期 sizeof/offsetof。
 *
 * 编译（工程根 = eratw-android/crates/host-ffi）：
 *   cc -std=c11 -Wall -Wextra -Werror -pedantic -I include -c tests/c/abi_layout.c
 *   cc -std=c11 -Wall -Wextra -Werror -pedantic -I include tests/c/abi_layout.c -o abi_layout
 *   ./abi_layout
 *
 * 它不链接 eratw_host_ffi：只证明「头文件可独立编译 + 布局与 Rust 侧一致」。
 * 运行期读数与 Rust `src/abi.rs` 的 offset_of 断言、以及 tests/abi_layout.rs 同值。
 */

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

#include "eratw_host.h"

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
  check_int("ERATW_HOST_ABI_MAJOR", (long)ERATW_HOST_ABI_MAJOR, 2);
  check_int("ERATW_HOST_ABI_MINOR", (long)ERATW_HOST_ABI_MINOR, 0);
  check_int("ERATW_HOST_ABI_VERSION", (long)ERATW_HOST_ABI_VERSION, 0x00020000);
  check_int("ERATW_INPUT_TEXT_CAP", (long)ERATW_INPUT_TEXT_CAP, 32);

  /* 错误码取值（int32_t 语义，成功 0，其余负）。 */
  check_int("ERATW_OK", (long)ERATW_OK, 0);
  check_int("ERATW_E_INVALID_ARG", (long)ERATW_E_INVALID_ARG, -1);
  check_int("ERATW_E_INVALID_HANDLE", (long)ERATW_E_INVALID_HANDLE, -2);
  check_int("ERATW_E_DECODE", (long)ERATW_E_DECODE, -3);
  check_int("ERATW_E_PANIC", (long)ERATW_E_PANIC, -4);
  check_int("ERATW_E_UNSUPPORTED", (long)ERATW_E_UNSUPPORTED, -5);
  check_int("ERATW_E_SURFACE", (long)ERATW_E_SURFACE, -6);
  check_int("ERATW_E_LIMIT", (long)ERATW_E_LIMIT, -8);

  /* EratwSurfaceDesc：48 B，指针字段在 32/40（8 B 对齐）。 */
  check_size("sizeof(EratwSurfaceDesc)", sizeof(EratwSurfaceDesc), 48);
  check_size("offsetof(struct_size)", offsetof(EratwSurfaceDesc, struct_size), 0);
  check_size("offsetof(abi_version)", offsetof(EratwSurfaceDesc, abi_version), 4);
  check_size("offsetof(kind)", offsetof(EratwSurfaceDesc, kind), 8);
  check_size("offsetof(width_px)", offsetof(EratwSurfaceDesc, width_px), 16);
  check_size("offsetof(height_px)", offsetof(EratwSurfaceDesc, height_px), 20);
  check_size("offsetof(scale)", offsetof(EratwSurfaceDesc, scale), 24);
  check_size("offsetof(window)", offsetof(EratwSurfaceDesc, window), 32);
  check_size("offsetof(display)", offsetof(EratwSurfaceDesc, display), 40);

  /* EratwInputEvent：76 B，text 在 44（4 B 对齐）。 */
  check_size("sizeof(EratwInputEvent)", sizeof(EratwInputEvent), 76);
  check_size("offsetof(kind)", offsetof(EratwInputEvent, kind), 4);
  check_size("offsetof(x)", offsetof(EratwInputEvent, x), 8);
  check_size("offsetof(y)", offsetof(EratwInputEvent, y), 12);
  check_size("offsetof(delta_x)", offsetof(EratwInputEvent, delta_x), 16);
  check_size("offsetof(delta_y)", offsetof(EratwInputEvent, delta_y), 20);
  check_size("offsetof(buttons)", offsetof(EratwInputEvent, buttons), 24);
  check_size("offsetof(modifiers)", offsetof(EratwInputEvent, modifiers), 28);
  check_size("offsetof(keycode)", offsetof(EratwInputEvent, keycode), 32);
  check_size("offsetof(focused)", offsetof(EratwInputEvent, focused), 36);
  check_size("offsetof(text_len)", offsetof(EratwInputEvent, text_len), 40);
  check_size("offsetof(text)", offsetof(EratwInputEvent, text), 44);

  /* EratwFrameStats：128 B 旧前缀 + 淘汰回执 272 B + 文字效果尾部 16 B = 416 B。 */
  check_size("sizeof(EratwFrameStats)", sizeof(EratwFrameStats), 416);
  check_size("offsetof(instances)", offsetof(EratwFrameStats, instances), 8);
  check_size("offsetof(draw_calls)", offsetof(EratwFrameStats, draw_calls), 16);
  check_size("offsetof(atlas_fill_bits)", offsetof(EratwFrameStats, atlas_fill_bits), 56);
  check_size("offsetof(image_fallbacks)", offsetof(EratwFrameStats, image_fallbacks), 88);
  check_size("offsetof(fmt_bc7)", offsetof(EratwFrameStats, fmt_bc7), 120);
  check_size("offsetof(missing_texture_count)", offsetof(EratwFrameStats, missing_texture_count), 128);
  check_size("offsetof(missing_texture_ids)", offsetof(EratwFrameStats, missing_texture_ids), 136);
  check_size("offsetof(missing_texture_ids_truncated)", offsetof(EratwFrameStats, missing_texture_ids_truncated), 392);
  check_size("offsetof(effect_runs)", offsetof(EratwFrameStats, effect_runs), 400);
  check_size("offsetof(effect_fallbacks)", offsetof(EratwFrameStats, effect_fallbacks), 408);

  if (failures != 0) {
    printf("abi_layout: %d 项不一致\n", failures);
    return 1;
  }
  printf("abi_layout: OK（ABI 2.0 / SurfaceDesc 48 / InputEvent 76 / FrameStats 416）\n");
  return 0;
}

package com.kotera.port.core.nativevm

/**
 * Rust `crates/vm-native`（`kotera_vm_native` cdylib）的 JNI 出口。
 *
 * 符号与 `crates/vm-native/src/jni.rs` 逐字符对应；装载与失败收口统一由
 * [NativeFlatBridge] 负责，其他代码不得直接调用或自行 `System.load*`。
 */
internal object NativeFlatApi {
    /** 打开只读产物（`program.erbc` 或含它的目录）；失败返回 0，详情见 [lastError]。 */
    @JvmStatic
    external fun openImage(path: String, enums: ByteArray): Long

    @JvmStatic
    external fun closeImage(handle: Long)

    /**
     * 构建 `[from, until)` 的扁平块，返回
     * `Object[] { int[] ops, int[] heads, int[] lines, int[] stream, int[] extraIds, String[] strings }`；
     * 原生产出的数组即最终数组（无二次拷贝）；失败返回 null，详情见 [lastError]。
     */
    @JvmStatic
    external fun buildBlock(handle: Long, from: Int, until: Int): Array<Any>?

    @JvmStatic
    external fun lastError(): String?
}

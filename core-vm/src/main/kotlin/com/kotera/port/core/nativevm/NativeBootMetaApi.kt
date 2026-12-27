package com.kotera.port.core.nativevm

/**
 * Rust `crates/vm-native`（`kotera_vm_native` cdylib）的侧车解析出口。
 *
 * 符号与 `crates/vm-native/src/jni.rs` 逐字符对应；装载与失败收口统一由
 * [NativeBootMetaBridge] 负责，其他代码不得直接调用或自行 `System.load*`。
 */
internal object NativeBootMetaApi {
    /**
     * 解析 `path` 指向的 `program.meta`，返回固定 43 槽的数组束（槽位与
     * [NativeBootMetaBridge] 的常量一一对应）；格式不支持/可疑时返回 null，详情见 [lastError]。
     *
     * `operatorNames` = `OperatorCode.entries` 的名字以 `\n` 拼接（下标 = 枚举序号）。
     */
    @JvmStatic
    external fun parseMeta(path: String, operatorNames: String): Array<Any>?

    @JvmStatic
    external fun lastError(): String?
}

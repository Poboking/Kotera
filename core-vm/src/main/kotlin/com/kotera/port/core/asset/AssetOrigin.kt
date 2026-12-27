package com.kotera.port.core.asset

/**
 * 资产来源四类（L6 的四类落成枚举）。**排序即优先级**：[rank] 大者胜。
 *
 * | origin | 物理位置 | 谁可写 | heal 行为 | 卸载行为 |
 * |---|---|---|---|---|
 * | [BUNDLED] | APK assets → 首次铺到 `gameRoot` | 仅安装器 | 内容不符即还原 | 不可卸载 |
 * | [PACK] | `gameRoot`（素材包落盘） | 素材包安装器 | 按 digest 还原 | 按 digest 删 |
 * | [MOD] | mod 目录内，**不落盘** | mod 作者 | 不参与 heal | 声明消失即失效，零残留 |
 * | [USER] | `gameRoot`（玩家手改/导入） | 玩家 | **永不还原** | 清理时按 digest 还原或删 |
 *
 * `MOD` 与 `USER` 走**读时覆盖**、不物化到 `gameRoot`：这一条同时解掉「插件卸载留残留」
 * 与「换图被 heal 打回」两个既有 bug（ASSETOWN §0.4/§0.6）。
 */
enum class AssetOrigin(val rank: Int, val token: String) {
    BUNDLED(0, "BUNDLED"),
    PACK(1, "PACK"),
    MOD(2, "MOD"),
    USER(3, "USER"),
    ;

    companion object {
        /** 大小写敏感、只认四个 token；认不出返回 `null`（调用方 fail-closed）。 */
        fun parse(token: String): AssetOrigin? = AssetOrigin.entries.firstOrNull { it.token == token }
    }
}

/** 所有权主体类别：与 [AssetOrigin] 一一对应，但保留独立维度（未来 `MOD` 可带作者域）。 */
enum class AssetOwnerKind(val token: String) {
    ENGINE("ENGINE"),
    PACK("PACK"),
    USER("USER"),
    MOD("MOD"),
    ;

    companion object {
        fun parse(token: String): AssetOwnerKind? = AssetOwnerKind.entries.firstOrNull { it.token == token }
    }
}

/**
 * 所有权主体 = 「谁声明了这个资产」。
 *
 * - `id` 必填（引擎 = `"engine"`，素材包 = packageId，mod = packageId，玩家 = `"user"`）；
 * - `version` 可空串（引擎版本 / 包版本 / mod 版本；玩家面恒空）。
 *
 * 身份 = (`key`, `origin`, `owner`)，三元组唯一；同键不同 owner 可共存，靠 [AssetClaim] 排序裁决。
 */
data class AssetOwner(
    val kind: AssetOwnerKind,
    val id: String,
    val version: String = "",
) {
    init {
        require(id.isNotBlank()) { "AssetOwner.id 不得为空（kind=$kind）" }
        require(id.length <= MAX_ID_LENGTH) { "AssetOwner.id 超长：${id.length} > $MAX_ID_LENGTH" }
        require(version.length <= MAX_ID_LENGTH) { "AssetOwner.version 超长：${version.length}" }
    }

    companion object {
        const val MAX_ID_LENGTH: Int = 128

        val ENGINE: AssetOwner = AssetOwner(AssetOwnerKind.ENGINE, "engine")
        val USER: AssetOwner = AssetOwner(AssetOwnerKind.USER, "user")

        fun pack(packageId: String, version: String = ""): AssetOwner =
            AssetOwner(AssetOwnerKind.PACK, packageId, version)

        fun mod(packageId: String, version: String = ""): AssetOwner =
            AssetOwner(AssetOwnerKind.MOD, packageId, version)
    }
}

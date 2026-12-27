/**
 * C 档：依赖同模块 jvmMain 兄弟 FamilyMod（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyMod.kt）
 */
package com.kotera.port.modfamily

/**
 * 一拍成长：相位序见 [DailyTick.step]（reconcile → 抽样 → 标死 → 长年龄 → 写计数 → 继任清扫）。
 *
 * 落点是同包扩展函数而非载体类成员：载体类函数数已贴顶（detekt TooManyFunctions），抽到类外
 * 后本函数语义与所有调用点完全不变（`mod.advanceOneDay()` 照旧；生产绑定点是 onEnable 里的
 * `family.growth` 任务）。
 */
fun FamilyMod.advanceOneDay() = dailyTick.step()

package com.eratw.port.core.mech.initiative

/**
 * 主动接近机制内部使用的角色引用（CONTRACT-HIMERA-W2 §3-M4）。
 *
 * 本层**只包运行期角色下标** [index]：它与 [com.eratw.port.core.mech.MechanicContext]
 * 约定的 `chara: Int` 同义，仅在当前会话 / 当前装配内有效。机制不直接拿
 * `CharacterTable`，也**不发明跨存档稳定身份**——W3 的 EntityId / 虚拟 NO 接线由宿主在
 * W2.5 装配时把运行期下标映射到稳定身份（见交付报告「需组长接线」）。
 *
 * 用值类而非裸 `Int`，是为了让本包内的 API 签名（[InitiativeMechanic.pick]、
 * [InitiativeMechanic.onRefused] 等）自带类型语义，避免与天数 / 回合数等整数混淆。
 */
@JvmInline
value class CharaRef(val index: Int)

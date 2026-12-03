package com.eratw.port.core.mech.check

/**
 * 检定概率公式（M7 check）。
 *
 * 单一归属（AGENTS §2 铁律 11）：`p = clamp(base + (atk - def) / K + mod, floor, ceil)`
 * 的计算与入参校验只在这里实现，[CheckResolver] 与测试都走它，避免调用方各写一份。
 */
object CheckFormula {
    /**
     * 计算检定成功率（已 clamp 到 [CheckConfig.floor]..[CheckConfig.ceil]）。
     *
     * @param attacker 攻击方属性（非负）。
     * @param defender 防守方属性（非负）。
     * @param kind 检定类型键（非空白）；基础概率取 [CheckConfig.baseByKind]，缺省用 defaultBase。
     * @param modifiers 概率增量列表（百分点，可正可负；必须全部有限）。
     * @throws IllegalArgumentException 任一入参非法。
     */
    fun probability(
        config: CheckConfig,
        attacker: Int,
        defender: Int,
        kind: String,
        modifiers: List<Double>,
    ): Double {
        validateInputs(attacker, defender, kind, modifiers)
        val base = config.baseByKind[kind] ?: config.defaultBase
        val attributeTerm = (attacker.toLong() - defender.toLong()).toDouble() / config.k
        val modifierTerm = modifiers.sum()
        val raw = base + attributeTerm + modifierTerm
        return raw.coerceIn(config.floor, config.ceil)
    }

    private fun validateInputs(
        attacker: Int,
        defender: Int,
        kind: String,
        modifiers: List<Double>,
    ) {
        require(attacker >= 0 && defender >= 0) {
            "检定属性不能为负：attacker=$attacker defender=$defender"
        }
        require(kind.isNotBlank()) { "检定类型 kind 不能为空" }
        require(modifiers.all { it.isFinite() }) { "检定修正值必须有限：$modifiers" }
    }
}

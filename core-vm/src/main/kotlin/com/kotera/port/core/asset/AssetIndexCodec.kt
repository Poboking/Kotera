package com.kotera.port.core.asset

/**
 * `asset-index.v1.json` 的**单行规范 JSON** 编解码（不引第三方依赖，core-vm 保持纯 JVM）。
 *
 * ## 线格式（写侧规范序 ⇒ 同输入逐字节相同）
 *
 * ```
 * {"format":1,"entries":[{"key":"bg/教室.png","origin":"PACK","owner":{"kind":"PACK","id":"pack.a","version":"1"},
 *  "bytes":12345,"sha256":"<64 hex>","priority":0,"seq":7}, ...]}
 * ```
 *
 * - 条目按 `key` 路径**升序**；同键内按 [AssetClaim] 降序（首条即胜者）；
 * - 字段序固定，不写空白；字符串只转义 `"` `\` 与控制字符（`\u00XX`），`/` 不转义；
 * - 只持久化 `BUNDLED` / `PACK` / `USER`；`MOD` 出现即判坏档（它是装载期事实，见 [AssetIndex]）。
 *
 * ## fail-closed（坏档不猜、不部分采信）
 *
 * 任一处不合法（超长 / 非 JSON / 未知字段 / format≠1 / 键非法 / sha 非 64 hex / 重复身份 /
 * `MOD` 落盘 / 数字越界）⇒ 抛 [AssetIndexFormatException]，**绝不**返回「跳过坏条目」的部分集。
 * 理由与 `ModDx3AssetMap` 同：部分采信会让「哪些资产生效」取决于坏条目在文件里的位置。
 *
 * ## 为什么手写解析器
 *
 * core-vm 依赖面里没有任何 JSON 库（`build.gradle.kts` 实测），为一个索引文件引 Gson/Jackson
 * 会把「纯 JVM + 零反射」的编译面撕开。这里只实现**本格式用到的子集**：对象 / 数组 /
 * 字符串 / 非负整数 / `true` `false` `null`，并对未知形态直接判坏。
 */
/** 单字段字符串上限（键另有 [AssetKey.MAX_LENGTH] 约束）。 */
private const val MAX_FIELD_CHARS: Int = 4096

object AssetIndexCodec {

    /** 索引文本上限（字符数）：真实索引为千级条目、百 KB 级；超限按坏档，不读进堆。 */
    const val MAX_TEXT_CHARS: Int = 16 * 1024 * 1024

    /** 条目上限：与 [MAX_TEXT_CHARS] 构成双闸，防坏档把解析拖进不可控规模。 */
    const val MAX_ENTRIES: Int = 200_000

    /** 嵌套深度上限（本格式实际 3 层）。 */
    private const val MAX_DEPTH: Int = 16

    /** 一个整数字面量的字符上限：符号位 + `Long.MIN_VALUE` 的 19 位数字。 */
    private const val MAX_INTEGER_CHARS: Int = 20

    /** 坏档异常：带「第几个字符 + 原因」，便于玩家报告里直接定位。 */
    class AssetIndexFormatException(message: String) : IllegalArgumentException(message)

    // ---------------------------------------------------------------- encode

    /** 编码为规范单行 JSON。 */
    fun encode(index: AssetIndex): String {
        val sb = StringBuilder(64 + index.size * 128)
        sb.append("{\"format\":").append(AssetIndex.FORMAT).append(",\"entries\":[")
        var first = true
        for (key in index.keys()) {
            for (claim in index.claims(key)) {
                if (claim.origin == AssetOrigin.MOD) {
                    throw AssetIndexFormatException("MOD claim 不得落盘：key=${key.path}")
                }
                if (!first) sb.append(',')
                first = false
                appendClaim(sb, claim)
            }
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendClaim(sb: StringBuilder, claim: AssetClaim) {
        sb.append("{\"key\":")
        appendString(sb, claim.key.path)
        sb.append(",\"origin\":")
        appendString(sb, claim.origin.token)
        sb.append(",\"owner\":{\"kind\":")
        appendString(sb, claim.owner.kind.token)
        sb.append(",\"id\":")
        appendString(sb, claim.owner.id)
        sb.append(",\"version\":")
        appendString(sb, claim.owner.version)
        sb.append("},\"bytes\":").append(claim.bytes)
        sb.append(",\"sha256\":")
        appendString(sb, claim.sha256)
        sb.append(",\"priority\":").append(claim.priority)
        sb.append(",\"seq\":").append(claim.seq)
        sb.append('}')
    }

    private fun appendString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    sb.append(HEX[(ch.code shr 12) and 0xF])
                    sb.append(HEX[(ch.code shr 8) and 0xF])
                    sb.append(HEX[(ch.code shr 4) and 0xF])
                    sb.append(HEX[ch.code and 0xF])
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private val HEX = "0123456789abcdef".toCharArray()

    // ---------------------------------------------------------------- decode

    /** 解码；坏档返回 `null`（调用方回落「无索引 = 旧行为」）。 */
    fun decodeOrNull(text: String): AssetIndex? = try {
        decode(text)
    } catch (_: AssetIndexFormatException) {
        null
    }

    /** 解码；坏档抛 [AssetIndexFormatException]。 */
    fun decode(text: String): AssetIndex {
        if (text.length > MAX_TEXT_CHARS) fail(0, "文本超长 ${text.length} > $MAX_TEXT_CHARS")
        val parser = JsonParser(text)
        val root = parser.parseDocument()
        return toIndex(root)
    }

    private fun toIndex(root: Any?): AssetIndex {
        val obj = root as? Map<*, *> ?: fail(0, "根节点必须是对象")
        requireExactKeys(obj, setOf("format", "entries"), "根节点")
        val format = obj["format"] as? Long ?: fail(0, "format 必须是整数")
        if (format != AssetIndex.FORMAT.toLong()) fail(0, "不认识的 format=$format（本端只认 ${AssetIndex.FORMAT}）")
        val entries = obj["entries"] as? List<*> ?: fail(0, "entries 必须是数组")
        if (entries.size > MAX_ENTRIES) fail(0, "条目超限 ${entries.size} > $MAX_ENTRIES")
        val claims = ArrayList<AssetClaim>(entries.size)
        for ((i, raw) in entries.withIndex()) {
            claims.add(toClaim(raw, i))
        }
        return try {
            AssetIndex.of(claims)
        } catch (e: IllegalArgumentException) {
            throw AssetIndexFormatException("索引不合法：${e.message}")
        }
    }

    private fun toClaim(raw: Any?, index: Int): AssetClaim {
        val obj = raw as? Map<*, *> ?: fail(0, "entries[$index] 必须是对象")
        requireExactKeys(obj, ENTRY_KEYS, "entries[$index]")
        val keyPath = obj["key"] as? String ?: fail(0, "entries[$index].key 必须是字符串")
        val key = AssetKey.of(keyPath) ?: fail(0, "entries[$index].key 非法：'${keyPath.take(80)}'")
        val originToken = obj["origin"] as? String ?: fail(0, "entries[$index].origin 必须是字符串")
        val origin = AssetOrigin.parse(originToken)
            ?: fail(0, "entries[$index].origin 未知：'$originToken'")
        if (origin == AssetOrigin.MOD) fail(0, "entries[$index] 出现 MOD：MOD 不落盘")
        val owner = toOwner(obj["owner"], index)
        val bytes = obj["bytes"] as? Long ?: fail(0, "entries[$index].bytes 必须是整数")
        if (bytes < 0) fail(0, "entries[$index].bytes 为负：$bytes")
        val sha = obj["sha256"] as? String ?: fail(0, "entries[$index].sha256 必须是字符串")
        if (!AssetClaim.isSha256Hex(sha)) fail(0, "entries[$index].sha256 非 64 位小写十六进制")
        val priorityLong = obj["priority"] as? Long ?: fail(0, "entries[$index].priority 必须是整数")
        if (priorityLong < Int.MIN_VALUE || priorityLong > Int.MAX_VALUE) {
            fail(0, "entries[$index].priority 越界：$priorityLong")
        }
        val seq = obj["seq"] as? Long ?: fail(0, "entries[$index].seq 必须是整数")
        return AssetClaim(key, origin, owner, bytes, sha, priorityLong.toInt(), seq)
    }

    private fun toOwner(raw: Any?, index: Int): AssetOwner {
        val obj = raw as? Map<*, *> ?: fail(0, "entries[$index].owner 必须是对象")
        requireExactKeys(obj, setOf("kind", "id", "version"), "entries[$index].owner")
        val kindToken = obj["kind"] as? String ?: fail(0, "entries[$index].owner.kind 必须是字符串")
        val kind = AssetOwnerKind.parse(kindToken)
            ?: fail(0, "entries[$index].owner.kind 未知：'$kindToken'")
        val id = obj["id"] as? String ?: fail(0, "entries[$index].owner.id 必须是字符串")
        val version = obj["version"] as? String ?: fail(0, "entries[$index].owner.version 必须是字符串")
        return try {
            AssetOwner(kind, id, version)
        } catch (e: IllegalArgumentException) {
            throw AssetIndexFormatException("entries[$index].owner 不合法：${e.message}")
        }
    }

    private fun requireExactKeys(obj: Map<*, *>, expected: Set<String>, where: String) {
        val actual = obj.keys.map { it as? String ?: fail(0, "$where 出现非字符串键") }.toSet()
        if (actual == expected) return
        val missing = expected - actual
        val unknown = actual - expected
        fail(0, "$where 字段不符：缺 $missing，多 $unknown")
    }

    private fun fail(offset: Int, reason: String): Nothing = throw AssetIndexFormatException("@$offset $reason")

    private val ENTRY_KEYS: Set<String> =
        setOf("key", "origin", "owner", "bytes", "sha256", "priority", "seq")

    // ---------------------------------------------------------------- parser

    /**
     * 只认本格式子集的递归下降解析器：对象 / 数组 / 字符串 / 非负整数 / `true` `false` `null`。
     * 浮点、指数、注释、尾随逗号、尾随内容一律判坏（不做宽容解析）。
     */
    private class JsonParser(private val src: String) {

        private var pos = 0

        fun parseDocument(): Any? {
            skipWs()
            val value = parseValue(0)
            skipWs()
            if (pos != src.length) fail("尾部有多余内容")
            return value
        }

        private fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) fail("嵌套过深 > $MAX_DEPTH")
            skipWs()
            if (pos >= src.length) fail("意外结束")
            return when (val ch = src[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                // 负号必须走整数解析：写侧 `priority` 是 Int，本类自己在 [appendClaim] 里
                // 会写出 `"-3"`，读侧若不收负号就会把**自己刚写出的索引**整档判坏
                // （[decodeOrNull] → null ⇒ 全部资产静默回落到旧行为）。
                else -> if (ch in '0'..'9' || ch == '-') parseLong() else fail("非法字符 '$ch'")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                val key = parseString()
                if (out.containsKey(key)) fail("重复字段 '$key'")
                skipWs()
                expect(':')
                out[key] = parseValue(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> fail("对象里期望 ',' 或 '}'")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(parseValue(depth + 1))
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> fail("数组里期望 ',' 或 ']'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (pos >= src.length) fail("字符串未闭合")
                val ch = src[pos++]
                when {
                    ch == '"' -> {
                        if (sb.length > MAX_FIELD_CHARS) fail("字段超长 ${sb.length}")
                        return sb.toString()
                    }
                    ch == '\\' -> sb.append(parseEscape())
                    ch.code < 0x20 -> fail("字符串内出现裸控制字符 0x${ch.code.toString(16)}")
                    else -> sb.append(ch)
                }
                if (sb.length > MAX_FIELD_CHARS) fail("字段超长 ${sb.length}")
            }
        }

        private fun parseEscape(): Char {
            if (pos >= src.length) fail("转义未闭合")
            return when (val esc = src[pos++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> parseUnicodeEscape()
                else -> fail("未知转义 '\\$esc'")
            }
        }

        private fun parseUnicodeEscape(): Char {
            if (pos + 4 > src.length) fail("\\u 转义不足 4 位")
            var value = 0
            repeat(4) {
                val ch = src[pos++]
                val digit = when (ch) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> fail("\\u 转义含非十六进制字符 '$ch'")
                }
                value = value * 16 + digit
            }
            return value.toChar()
        }

        /**
         * 整数：可选负号 + 十进制数字，不收小数 / 指数 / 前导 `+`。
         *
         * 负号不是「宽容解析」：写侧 [appendClaim] 直接 `append(claim.priority)`（Int），
         * 而 [AssetClaim.priority] 的语义是「大者胜」，负值 = 明确的最低档 ——
         * 读侧不收负号就会让「本类写出的文本」被判坏档，整份索引连同其余条目一起失效。
         */
        private fun parseLong(): Long {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            val digitsAt = pos
            while (pos < src.length && src[pos] in '0'..'9') pos++
            if (pos == digitsAt) fail("整数缺数字")
            if (pos < src.length) {
                val next = src[pos]
                if (next == '.' || next == 'e' || next == 'E') fail("只接受整数（不支持小数/指数）")
            }
            val text = src.substring(start, pos)
            // 20 = 符号位 + Long.MIN_VALUE 的 19 位数字；只作「别把超长数字串交给 toLong」的闸。
            if (text.length > MAX_INTEGER_CHARS) fail("整数过长 '$text'")
            return text.toLongOrNull() ?: fail("整数非法 '$text'")
        }

        private fun parseLiteral(literal: String, value: Any?): Any? {
            if (!src.startsWith(literal, pos)) fail("非法字面量")
            pos += literal.length
            return value
        }

        private fun expect(ch: Char) {
            skipWs()
            if (pos >= src.length || src[pos] != ch) fail("期望 '$ch'")
            pos++
        }

        private fun peek(): Char = if (pos < src.length) src[pos] else fail("意外结束")

        private fun skipWs() {
            while (pos < src.length) {
                val ch = src[pos]
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') pos++ else return
            }
        }

        private fun fail(reason: String): Nothing = throw AssetIndexFormatException("@$pos $reason")
    }
}

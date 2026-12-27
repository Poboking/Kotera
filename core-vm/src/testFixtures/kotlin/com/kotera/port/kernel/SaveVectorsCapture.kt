package com.kotera.port.kernel

import com.kotera.port.core.data.save.SaveData
import com.kotera.port.core.data.save.SaveEntry
import com.kotera.port.core.data.save.SaveFormat
import com.kotera.port.core.data.save.SaveFormatException
import com.kotera.port.core.fn.SaveFileKind
import com.kotera.port.core.host.NumberCulture
import com.kotera.port.core.save.SaveCodec
import com.kotera.port.core.save.SaveConfig
import com.kotera.port.core.save.SaveTextFormat
import com.kotera.port.core.vars.VariableRegistry
import com.kotera.port.spi.TextCharset
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

// WAVE-18 K0-SAVE-ORACLE: capture the Kotlin save codec (SaveFormat / SaveTextFormat /
// SaveCodec) as deterministic oracle vectors. This file only drives real production
// entry points and records their observable results as bytes + sha256; no save logic
// lives here. Every vector row carries one repo-relative Kotlin anchor
// (`core-vm/src/jvmMain/kotlin/.../SaveFormat.kt:<line>`) that names the line owning
// the behaviour being pinned.

private const val SF = "core-vm/src/jvmMain/kotlin/com/kotera/port/core/data/save/SaveFormat.kt"
private const val TF = "core-vm/src/jvmMain/kotlin/com/kotera/port/core/save/SaveTextFormat.kt"
private const val CODEC = "core-vm/src/jvmMain/kotlin/com/kotera/port/core/save/SaveCodec.kt"

private val HEX = "0123456789abcdef".toCharArray()
private val MAGIC_PLAIN = SaveFormat.MAGIC_PLAIN.toLong()
private val MAGIC_GZIP = SaveFormat.MAGIC_GZIP.toLong()

private class SaveVecFail(message: String) : RuntimeException(message)

private class Row(
    val id: String,
    val cls: String,
    val tags: String,
    val input: String,
    val inputSha: String,
    val inputSize: Long,
    val outcome: String,
    val result: String,
    val anchor: String,
    val note: String,
)

private fun anc(file: String, line: Int): String = "$file:$line"

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append(HEX[v ushr 4]).append(HEX[v and 0xF])
    }
    return sb.toString()
}

private fun utf16leBytes(s: String): ByteArray = s.toByteArray(Charsets.UTF_16LE)

private fun hex4(c: Int): String = "" + HEX[(c ushr 12) and 0xF] + HEX[(c ushr 8) and 0xF] +
    HEX[(c ushr 4) and 0xF] + HEX[c and 0xF]

/** One-line TSV-safe escaping: control chars / lone surrogates become \t \n \r \uXXXX. */
private fun esc(s: String): String {
    val sb = StringBuilder(s.length + 8)
    var i = 0
    while (i < s.length) {
        val c = s[i].code
        if (c in 0xD800..0xDBFF && i + 1 < s.length && s[i + 1].code in 0xDC00..0xDFFF) {
            sb.append(s[i]).append(s[i + 1])
            i += 2
            continue
        }
        when {
            c == '\\'.code -> sb.append("\\\\")
            c == '\t'.code -> sb.append("\\t")
            c == '\n'.code -> sb.append("\\n")
            c == '\r'.code -> sb.append("\\r")
            c < 0x20 || c == 0x7F || c in 0x80..0x9F || c in 0xD800..0xDFFF ->
                sb.append("\\u").append(hex4(c))
            else -> sb.append(c.toChar())
        }
        i++
    }
    return sb.toString()
}

private fun oneLine(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

// ---------- deterministic model canonicalization ----------

private fun shaOfInts(v: LongArray): String {
    val o = ByteArrayOutputStream()
    for (x in v) o.write(i64le(x))
    return sha256Hex(o.toByteArray())
}

private fun shaOfDoubles(v: DoubleArray): String {
    val o = ByteArrayOutputStream()
    for (x in v) o.write(i64le(java.lang.Double.doubleToRawLongBits(x)))
    return sha256Hex(o.toByteArray())
}

private fun shaOfStrings(v: Array<String?>): String {
    val o = ByteArrayOutputStream()
    for (x in v) {
        if (x == null) {
            o.write(i32le(-1))
        } else {
            o.write(i32le(x.length))
            o.write(utf16leBytes(x))
        }
    }
    return sha256Hex(o.toByteArray())
}

private fun shaOfPairs(v: List<Pair<String, String>>): String {
    val o = ByteArrayOutputStream()
    for ((k, x) in v) {
        o.write(i32le(k.length))
        o.write(utf16leBytes(k))
        o.write(i32le(x.length))
        o.write(utf16leBytes(x))
    }
    return sha256Hex(o.toByteArray())
}

private fun entryLine(e: SaveEntry): String = when (e) {
    is SaveEntry.IntValue -> "IntValue|key=${esc(e.key)}|v=${e.value}"
    is SaveEntry.IntArray1 -> "IntArray1|key=${esc(e.key)}|n=${e.values.size}|sha=${shaOfInts(e.values)}"
    is SaveEntry.IntArray2 -> "IntArray2|key=${esc(e.key)}|dims=${e.dim0}x${e.dim1}|n=${e.values.size}|sha=${shaOfInts(e.values)}"
    is SaveEntry.IntArray3 -> "IntArray3|key=${esc(e.key)}|dims=${e.dim0}x${e.dim1}x${e.dim2}|n=${e.values.size}|sha=${shaOfInts(e.values)}"
    is SaveEntry.FloatValue -> "FloatValue|key=${esc(e.key)}|bits=${java.lang.Long.toHexString(java.lang.Double.doubleToRawLongBits(e.value))}"
    is SaveEntry.FloatArray1 -> "FloatArray1|key=${esc(e.key)}|n=${e.values.size}|sha=${shaOfDoubles(e.values)}"
    is SaveEntry.FloatArray2 -> "FloatArray2|key=${esc(e.key)}|dims=${e.dim0}x${e.dim1}|n=${e.values.size}|sha=${shaOfDoubles(e.values)}"
    is SaveEntry.FloatArray3 -> "FloatArray3|key=${esc(e.key)}|dims=${e.dim0}x${e.dim1}x${e.dim2}|n=${e.values.size}|sha=${shaOfDoubles(e.values)}"
    is SaveEntry.StrValue -> "StrValue|key=${esc(e.key)}|v=${esc(e.value)}"
    is SaveEntry.StrArray1 -> "StrArray1|key=${esc(e.key)}|n=${e.values.size}|sha=${shaOfStrings(e.values)}"
    is SaveEntry.StrArray2 -> "StrArray2|key=${esc(e.key)}|dims=${e.dim0}x${e.dim1}|n=${e.values.size}|sha=${shaOfStrings(e.values)}"
    is SaveEntry.StrArray3 -> "StrArray3|key=${esc(e.key)}|dims=${e.dim0}x${e.dim1}x${e.dim2}|n=${e.values.size}|sha=${shaOfStrings(e.values)}"
    is SaveEntry.MapValue -> "MapValue|key=${esc(e.key)}|n=${e.entries.size}|sha=${shaOfPairs(e.entries)}"
    is SaveEntry.XmlValue -> "XmlValue|key=${esc(e.key)}|len=${e.xml.length}|sha=${sha256Hex(utf16leBytes(e.xml))}"
    is SaveEntry.DataTableValue -> "DataTableValue|key=${esc(e.key)}|schemaLen=${e.schemaXml.length}" +
        "|schemaSha=${sha256Hex(utf16leBytes(e.schemaXml))}|dataLen=${e.dataXml.length}" +
        "|dataSha=${sha256Hex(utf16leBytes(e.dataXml))}"
    SaveEntry.Separator -> "Separator"
}

private fun canonicalModel(d: SaveData): String = buildString {
    append("fileType=").append(d.fileType.name).append('\n')
    append("uniqueCode=").append(d.uniqueCode).append('\n')
    append("scriptVersion=").append(d.scriptVersion).append('\n')
    append("text=").append(esc(d.text)).append('\n')
    append("characters=").append(d.characters.size).append('\n')
    for ((ci, block) in d.characters.withIndex()) {
        append("character[").append(ci).append("].size=").append(block.size).append('\n')
        for ((j, e) in block.withIndex()) {
            append("character[").append(ci).append("][").append(j).append("]=").append(entryLine(e)).append('\n')
        }
    }
    append("variables=").append(d.variables.size).append('\n')
    for ((j, e) in d.variables.withIndex()) {
        append("variables[").append(j).append("]=").append(entryLine(e)).append('\n')
    }
    append("emData=").append(d.emData.size).append('\n')
    for ((j, e) in d.emData.withIndex()) {
        append("emData[").append(j).append("]=").append(entryLine(e)).append('\n')
    }
}

private fun digestModel(d: SaveData): String = sha256Hex(canonicalModel(d).toByteArray(Charsets.UTF_8))

private fun freshCopy(d: SaveData): SaveData = SaveData(
    fileType = d.fileType,
    uniqueCode = d.uniqueCode,
    scriptVersion = d.scriptVersion,
    text = d.text,
    characters = d.characters,
    variables = d.variables,
    emData = d.emData,
    compressed = d.compressed,
    version = d.version,
)

private fun typeName(e: SaveEntry): String = when (e) {
    is SaveEntry.IntValue -> "IntValue"
    is SaveEntry.IntArray1 -> "IntArray1"
    is SaveEntry.IntArray2 -> "IntArray2"
    is SaveEntry.IntArray3 -> "IntArray3"
    is SaveEntry.FloatValue -> "FloatValue"
    is SaveEntry.FloatArray1 -> "FloatArray1"
    is SaveEntry.FloatArray2 -> "FloatArray2"
    is SaveEntry.FloatArray3 -> "FloatArray3"
    is SaveEntry.StrValue -> "StrValue"
    is SaveEntry.StrArray1 -> "StrArray1"
    is SaveEntry.StrArray2 -> "StrArray2"
    is SaveEntry.StrArray3 -> "StrArray3"
    is SaveEntry.MapValue -> "MapValue"
    is SaveEntry.XmlValue -> "XmlValue"
    is SaveEntry.DataTableValue -> "DataTableValue"
    SaveEntry.Separator -> "Separator"
}

// ---------- raw byte helpers (payload crafting for reject vectors) ----------

private fun u16le(v: Int): ByteArray =
    byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())

private fun i32le(v: Int): ByteArray = byteArrayOf(
    (v and 0xFF).toByte(),
    ((v ushr 8) and 0xFF).toByte(),
    ((v ushr 16) and 0xFF).toByte(),
    ((v ushr 24) and 0xFF).toByte(),
)

private fun i64le(v: Long): ByteArray {
    val b = ByteArray(8)
    for (k in 0 until 8) b[k] = ((v ushr (8 * k)) and 0xFF).toByte()
    return b
}

private fun s7(n: Int): ByteArray {
    val o = ByteArrayOutputStream()
    var v = n
    while (v >= 0x80) {
        o.write((v and 0x7F) or 0x80)
        v = v ushr 7
    }
    o.write(v)
    return o.toByteArray()
}

private fun strLe(s: String): ByteArray {
    val o = ByteArrayOutputStream()
    o.write(s7(s.length * 2))
    o.write(utf16leBytes(s))
    return o.toByteArray()
}

private fun varIntEnc(v: Long): ByteArray = when {
    v in 0L..207L -> byteArrayOf(v.toByte())
    v in -32768L..32767L -> byteArrayOf(208.toByte()) + u16le(v.toInt())
    v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> byteArrayOf(209.toByte()) + i32le(v.toInt())
    else -> byteArrayOf(210.toByte()) + i64le(v)
}

private fun cat(vararg parts: ByteArray): ByteArray {
    val o = ByteArrayOutputStream()
    for (p in parts) o.write(p)
    return o.toByteArray()
}

private fun containerHeader(magic: Long, version: Int, tableCount: Int = 0): ByteArray =
    cat(i64le(magic), i32le(version), i32le(tableCount))

private fun gzipBytes(raw: ByteArray): ByteArray {
    val o = ByteArrayOutputStream()
    GZIPOutputStream(o).use { it.write(raw) }
    return o.toByteArray()
}

private fun payloadHead(type: Int, unique: Long = 1L, script: Long = 4981L, text: String = ""): ByteArray =
    cat(byteArrayOf(type.toByte()), i64le(unique), i64le(script), strLe(text))

private fun validNormalPayload(unique: Long = 1L, text: String = "t"): ByteArray =
    cat(payloadHead(0, unique, 4981L, text), i64le(0L), byteArrayOf(0xFF.toByte()), byteArrayOf(0xFF.toByte()))

private fun tagEntry(tag: Int, key: String, body: ByteArray = ByteArray(0)): ByteArray =
    cat(byteArrayOf(tag.toByte()), strLe(key), body)

// ---------- models ----------

private fun minimalNormal(
    text: String = "save 中文😀",
    compressed: Boolean = true,
    unique: Long = 7L,
    script: Long = 4981L,
): SaveData = SaveData(SaveFileKind.NORMAL, unique, script, text, compressed = compressed)

private fun normalFull(compressed: Boolean): SaveData = SaveData(
    fileType = SaveFileKind.NORMAL,
    uniqueCode = 1234567890123456789L,
    scriptVersion = 4981L,
    text = "GAME;1;2 line1\n中文😀 line2",
    characters = listOf(
        listOf(
            SaveEntry.IntValue("NO", 3L),
            SaveEntry.IntValue("TALENT", -5L),
            SaveEntry.StrValue("CALLNAME", "阿露"),
            SaveEntry.IntArray1("CFLAG", longArrayOf(0, 1, 0, 2, 0, 0, 7)),
            SaveEntry.IntArray2("CDFLAG", 2, 3, longArrayOf(0, 0, 0, 0, 5, 0)),
            SaveEntry.IntArray3("CINT3", 2, 2, 2, longArrayOf(0, 1, 0, 0, 0, 0, 0, -9)),
            SaveEntry.Separator,
            SaveEntry.IntValue("UINT", 42L),
            SaveEntry.StrValue("USTR", "user"),
            SaveEntry.StrArray1("USTRARR", arrayOf<String?>("x", "末😀")),
        ),
        listOf(
            SaveEntry.IntValue("NO", 7L),
            SaveEntry.Separator,
            SaveEntry.IntValue("UINT", -1L),
        ),
    ),
    variables = listOf(
        SaveEntry.IntValue("DAY", 1L),
        SaveEntry.IntValue("NEG", -9000000000L),
        SaveEntry.IntArray1("FLAG", longArrayOf(0, 0, 3, 0, 0, 0, -1)),
        SaveEntry.IntArray2("DA", 2, 2, longArrayOf(0, 0, 0, 0)),
        SaveEntry.IntArray3("TA", 2, 1, 2, longArrayOf(1, 0, 0, 0)),
        SaveEntry.FloatValue("RF", 1.5),
        SaveEntry.FloatValue("NEGZERO", -0.0),
        SaveEntry.FloatArray1("FA", doubleArrayOf(0.0, 2.25, 0.0)),
        SaveEntry.FloatArray2("FA2", 2, 2, doubleArrayOf(1.0, 0.0, 0.0, 2.0)),
        SaveEntry.FloatArray3("FA3", 2, 1, 2, doubleArrayOf(0.0, -1.25, 3.5, 0.0)),
        SaveEntry.StrValue("SAVESTR", "字符串😀"),
        SaveEntry.StrValue("EMPTYSTR", ""),
        SaveEntry.StrArray1("RESULTS", arrayOf<String?>("a", "b😀")),
        SaveEntry.StrArray2("STR2", 2, 2, arrayOf<String?>("q", "w", "e", "r")),
        SaveEntry.StrArray3("STR3", 2, 1, 2, arrayOf<String?>("s", "t", "u", "v")),
        SaveEntry.MapValue("SAVEMAP", listOf("k1" to "v1", "k2" to "", "空" to "值😀")),
        SaveEntry.XmlValue("SAVEXML", "<root a=\"1\">中文</root>"),
        SaveEntry.DataTableValue("SAVEDT", "<xs:schema/>", "<Document><Row><c>1</c></Row></Document>"),
    ),
    emData = listOf(
        SaveEntry.MapValue("MAP", listOf("a" to "b")),
        SaveEntry.XmlValue("XML", "<x/>"),
        SaveEntry.DataTableValue("DT", "<s/>", "<d/>"),
    ),
    compressed = compressed,
)

private fun globalFull(compressed: Boolean): SaveData = SaveData(
    fileType = SaveFileKind.GLOBAL,
    uniqueCode = 99L,
    scriptVersion = 4981L,
    text = "global text",
    variables = listOf(
        SaveEntry.IntValue("GDAY", 12L),
        SaveEntry.IntArray1("GFLAG", longArrayOf(1, 0, 0, 8)),
        SaveEntry.StrValue("GSTR", "g"),
        SaveEntry.MapValue("GMAP", listOf("x" to "y")),
    ),
    emData = listOf(SaveEntry.MapValue("EM", listOf("a" to "b"))),
    compressed = compressed,
)

private fun varFull(compressed: Boolean): SaveData = SaveData(
    fileType = SaveFileKind.VAR,
    uniqueCode = 5L,
    scriptVersion = 4981L,
    text = "var text",
    variables = listOf(
        SaveEntry.IntValue("DAY", 4L),
        SaveEntry.StrValue("S", "v"),
    ),
    compressed = compressed,
)

private fun charvarFull(compressed: Boolean): SaveData = SaveData(
    fileType = SaveFileKind.CHARVAR,
    uniqueCode = 8L,
    scriptVersion = 4981L,
    text = "chara var",
    characters = listOf(
        listOf(SaveEntry.IntValue("NO", 1L), SaveEntry.IntArray1("CFLAG", longArrayOf(9, 0, 0))),
        listOf(SaveEntry.Separator, SaveEntry.StrValue("U", "u")),
    ),
    compressed = compressed,
)

private fun textModel(
    kind: SaveFileKind = SaveFileKind.NORMAL,
    text: String = "txt 中文😀",
    vars: List<SaveEntry> = emptyList(),
): SaveData = SaveData(kind, 7L, 4981L, text, variables = vars, compressed = false)

/** Maps a text-reader exception message to the SaveTextFormat.kt line that threw it. */
private fun textErrorAnchor(msg: String): String? = when {
    msg.startsWith("存档第 ") -> anc(TF, 1235)
    msg.startsWith("存档在读取字符串时意外结束") -> anc(TF, 1228)
    msg.startsWith("扩展行的键值格式不正确") -> anc(TF, 1341)
    msg.startsWith("扩展段里出现了") -> anc(TF, 1338)
    msg.startsWith("文本格式只支持") -> anc(TF, 709)
    else -> null
}

// ---------- generator ----------

private class Gen(val dir: Path, val save03: Path) {
    private val registry = VariableRegistry()
    private val blobDir: Path = dir.resolve("blobs")
    val rows = ArrayList<Row>()
    val decodeRows = ArrayList<String>()
    val mismatches = ArrayList<String>()
    var real: SaveData? = null
    var realBytes: ByteArray? = null
    var realModelSha: String? = null
    var realFreshSha: String? = null
    var realIdemSha: String? = null
    var realPayloadSha: String? = null

    fun prepare() {
        Files.createDirectories(blobDir)
        Files.list(blobDir).use { st -> st.filter { Files.isRegularFile(it) }.forEach { Files.delete(it) } }
    }

    private fun blob(id: String, bytes: ByteArray): String {
        Files.write(blobDir.resolve("$id.bin"), bytes)
        return "blob:blobs/$id.bin"
    }

    private fun add(
        id: String, cls: String, tags: String, input: String, inputSha: String, inputSize: Long,
        outcome: String, result: String, anchor: String, note: String,
    ) {
        rows.add(Row(id, cls, tags, input, inputSha, inputSize, outcome, result, anchor, oneLine(note)))
    }

    // ----- real save03 -----

    fun stageReal() {
        val bytes = Files.readAllBytes(save03)
        val data = SaveFormat.read(bytes)
        val modelSha = digestModel(data)
        val freshEnc = SaveFormat.write(freshCopy(data))
        val idem = SaveFormat.write(data)
        if (!idem.contentEquals(bytes)) throw SaveVecFail("real_save03: write(read(bytes)) 未保持原字节")
        val payload = SaveFormat.sourcePayloadOf(bytes)
        real = data
        realBytes = bytes
        realModelSha = modelSha
        realFreshSha = sha256Hex(freshEnc)
        realIdemSha = sha256Hex(idem)
        realPayloadSha = payload?.let { sha256Hex(it) } ?: "-"
        add(
            "real_save03_decode", "real", "real,save03,binary", "file:fixtures/saves/save03.sav",
            sha256Hex(bytes), bytes.size.toLong(), "accept-binary",
            "model_sha256=$modelSha;encoded_sha256=${sha256Hex(freshEnc)};encoded_size=${freshEnc.size}" +
                ";idempotent_write_sha256=${sha256Hex(idem)};payload_sha256=${realPayloadSha}" +
                ";payload_size=${payload?.size ?: -1};compressed=${data.compressed};fileType=${data.fileType.name}",
            anc(SF, 237),
            "真实 save03.sav：SaveFormat.read 解码 → fresh SaveData 重编码（encoded_sha256）；" +
                "idempotent_write 走 SaveFormat.kt:586 的 sourceFile 短路；payload=sourcePayloadOf 解压正文",
        )
        val header = SaveFormat.peek(bytes) ?: throw SaveVecFail("real_save03: peek 返回 null")
        add(
            "real_save03_peek", "real", "real,save03,peek", "file:fixtures/saves/save03.sav",
            sha256Hex(bytes), bytes.size.toLong(), "accept-peek",
            "binary=${header.binary};gzip=${header.gzip};version=${header.version};fileType=${header.fileType.name}" +
                ";uniqueCode=${header.uniqueCode};scriptVersion=${header.scriptVersion};text=${esc(header.text)}",
            anc(SF, 400), "SaveFormat.peek 全头探测（含正文解压后的头字段）",
        )
        val headerPrefix = SaveFormat.peekHeader(bytes) ?: throw SaveVecFail("real_save03: peekHeader 返回 null")
        add(
            "real_save03_peek_header", "real", "real,save03,peek-header", "file:fixtures/saves/save03.sav",
            sha256Hex(bytes), bytes.size.toLong(), "accept-peek-header",
            "binary=${headerPrefix.binary};gzip=${headerPrefix.gzip};version=${headerPrefix.version}" +
                ";fileType=${headerPrefix.fileType.name};uniqueCode=${headerPrefix.uniqueCode}" +
                ";scriptVersion=${headerPrefix.scriptVersion};text=${esc(headerPrefix.text)}",
            anc(SF, 434), "SaveFormat.peekHeader 头前缀解压探测（CHKDATA 列表口径）",
        )
        val cfgBin = SaveConfig(systemSaveInBinary = true)
        val codecDecoded = SaveCodec.read(bytes, registry, SaveFileKind.NORMAL)
        if (digestModel(codecDecoded) != modelSha) throw SaveVecFail("real_save03: SaveCodec.read 模型 digest 与 SaveFormat.read 不一致")
        val codecEnc = SaveCodec.write(codecDecoded, registry, cfgBin)
        val codecBack = SaveCodec.read(codecEnc, registry, SaveFileKind.NORMAL)
        if (digestModel(codecBack) != modelSha) throw SaveVecFail("real_save03: SaveCodec 往返模型 digest 不稳定")
        add(
            "real_save03_codec_roundtrip", "real", "real,codec,binary", "file:fixtures/saves/save03.sav",
            sha256Hex(bytes), bytes.size.toLong(), "accept-codec-binary",
            "isBinary=${SaveCodec.isBinary(bytes)};model_sha256=$modelSha;encoded_sha256=${sha256Hex(codecEnc)}" +
                ";encoded_size=${codecEnc.size};reencoded_model_sha256=${digestModel(codecBack)}",
            anc(CODEC, 60), "SaveCodec.read(60) 分派 → SaveFormat.read；SaveCodec.write(77) → SaveFormat.writeTo",
        )
        buildDecodeRows(data, bytes, modelSha)
    }

    private fun buildDecodeRows(data: SaveData, bytes: ByteArray, modelSha: String) {
        decodeRows.add("# kotera save03.sav decode table (truth from Kotlin SaveFormat.read; WAVE-18 K0-SAVE-ORACLE)")
        decodeRows.add("# input=fixtures/saves/save03.sav input_sha256=${sha256Hex(bytes)} input_size=${bytes.size}")
        decodeRows.add(
            "# model_sha256=$modelSha fileType=${data.fileType.name} uniqueCode=${data.uniqueCode}" +
                " scriptVersion=${data.scriptVersion} compressed=${data.compressed} text=${esc(data.text)}",
        )
        decodeRows.add("# characters=${data.characters.size} variables=${data.variables.size} emData=${data.emData.size}")
        decodeRows.add("layer\tindex\ttype\tkey\tdetail")
        for ((ci, block) in data.characters.withIndex()) {
            for ((j, e) in block.withIndex()) {
                decodeRows.add("chara[$ci]\t$j\t${typeName(e)}\t${esc(e.key)}\t${entryLine(e)}")
            }
        }
        for ((j, e) in data.variables.withIndex()) {
            decodeRows.add("variables\t$j\t${typeName(e)}\t${esc(e.key)}\t${entryLine(e)}")
        }
        for ((j, e) in data.emData.withIndex()) {
            decodeRows.add("emData\t$j\t${typeName(e)}\t${esc(e.key)}\t${entryLine(e)}")
        }
    }

    // ----- binary writer/reader accept -----

    fun writeBinary(id: String, modelName: String, data: SaveData, tags: String, note: String) {
        val canon = canonicalModel(data).toByteArray(Charsets.UTF_8)
        val mSha = sha256Hex(canon)
        val bytes = SaveFormat.write(data)
        val ref = blob("$id.encoded", bytes)
        if (!SaveFormat.isBinaryContainer(bytes) || !SaveCodec.isBinary(bytes)) {
            throw SaveVecFail("$id: SaveFormat.write 产物未被判为二进制容器")
        }
        val decoded = SaveFormat.read(bytes)
        val dSha = digestModel(decoded)
        if (dSha != mSha) throw SaveVecFail("$id: 二进制往返模型 digest 不符 want=$mSha got=$dSha")
        val viaCodec = SaveCodec.read(bytes, registry, data.fileType)
        if (digestModel(viaCodec) != mSha) throw SaveVecFail("$id: SaveCodec.read 与 SaveFormat.read 模型 digest 不一致")
        val reenc = SaveFormat.write(freshCopy(decoded))
        if (!reenc.contentEquals(bytes)) throw SaveVecFail("$id: fresh 重编码与 write 产物不一致")
        add(
            id, "write-binary", tags, "model:$modelName", mSha, canon.size.toLong(), "accept-binary",
            "encoded_sha256=${sha256Hex(bytes)};encoded_size=${bytes.size};decoded_model_sha256=$dSha" +
                ";reencoded_sha256=${sha256Hex(reenc)};encoded_blob=$ref;compressed=${decoded.compressed};fileType=${decoded.fileType.name}",
            anc(SF, 566),
            note + "；支持锚 SaveFormat.kt:566 write(566)/writePayload(619)/encodePayload(601)/writeTo(586)",
        )
    }

    fun acceptBinary(id: String, inputRef: String, inputBytes: ByteArray, tags: String, anchor: String, note: String, expectCompressed: Boolean? = null) {
        val data = SaveFormat.read(inputBytes)
        if (expectCompressed != null && data.compressed != expectCompressed) {
            throw SaveVecFail("$id: compressed 期望 $expectCompressed 实际 ${data.compressed}")
        }
        val dSha = digestModel(data)
        val reenc = SaveFormat.write(freshCopy(data))
        val idem = SaveFormat.write(data)
        add(
            id, "read-binary", tags, inputRef, sha256Hex(inputBytes), inputBytes.size.toLong(), "accept-binary",
            "model_sha256=$dSha;encoded_sha256=${sha256Hex(reenc)};encoded_size=${reenc.size}" +
                ";idempotent_write_equal_input=${idem.contentEquals(inputBytes)};compressed=${data.compressed}" +
                ";fileType=${data.fileType.name}",
            anchor, note,
        )
    }

    fun rejectBinary(
        id: String, tags: String, bytes: ByteArray, expectPrefix: String, anchor: String, note: String,
    ) {
        val ref = blob("$id.in", bytes)
        val msg = try {
            SaveFormat.read(bytes)
            throw SaveVecFail("$id: 期望 SaveFormatException，实际被接受")
        } catch (e: SaveFormatException) {
            e.message ?: ""
        } catch (e: Throwable) {
            throw SaveVecFail("$id: 期望 SaveFormatException，实际 ${e.javaClass.name}: ${e.message}")
        }
        if (!msg.startsWith(expectPrefix)) {
            mismatches.add("MSG-MISMATCH\t$id\texpected=[$expectPrefix]\tactual=[$msg]")
        }
        add(
            id, "reject-binary", tags, ref, sha256Hex(bytes), bytes.size.toLong(), "reject-binary",
            "error=SaveFormatException;message=${esc(msg)}", anchor, note,
        )
    }

    // ----- text -----

    private fun writeTextBytes(data: SaveData, cfg: SaveConfig): ByteArray =
        SaveTextFormat.write(
            data, registry, cfg.newline, cfg.charset, cfg.writeBom, NumberCulture.ROOT,
            cfg.textExtensionSegments,
        )

    fun writeText(id: String, modelName: String, data: SaveData, cfg: SaveConfig, tags: String, note: String): ByteArray {
        val bytes = writeTextBytes(data, cfg)
        val ref = blob("$id.encoded", bytes)
        val d1 = SaveTextFormat.read(
            bytes, registry, data.fileType, locale = NumberCulture.ROOT,
            segments = cfg.textExtensionSegments,
        )
        val reenc = writeTextBytes(freshCopy(d1), cfg)
        if (!reenc.contentEquals(bytes)) {
            throw SaveVecFail("$id: write→read→write 不闭合 input=${sha256Hex(bytes)} reenc=${sha256Hex(reenc)}")
        }
        val canon = canonicalModel(data).toByteArray(Charsets.UTF_8)
        add(
            id, "write-text", tags, "model:$modelName", sha256Hex(canon), canon.size.toLong(), "accept-text",
            "encoded_sha256=${sha256Hex(bytes)};encoded_size=${bytes.size}" +
                ";decoded_model_sha256=${digestModel(d1)};reencoded_sha256=${sha256Hex(reenc)}" +
                ";encoded_blob=$ref;fileType=${d1.fileType.name}",
            anc(TF, 377), note,
        )
        return bytes
    }

    fun acceptText(
        id: String, bytes: ByteArray, kind: SaveFileKind, cfg: SaveConfig, tags: String,
        viaCodec: Boolean, expectSameReencode: Boolean, anchor: String, note: String,
    ) {
        val ref = blob("$id.in", bytes)
        val data = if (viaCodec) {
            if (SaveFormat.isBinaryContainer(bytes)) throw SaveVecFail("$id: viaCodec 期望文本分支但 isBinaryContainer=true")
            SaveCodec.read(bytes, registry, kind, config = cfg)
        } else {
            SaveTextFormat.read(bytes, registry, kind, locale = NumberCulture.ROOT, segments = cfg.textExtensionSegments)
        }
        val modelSha = digestModel(data)
        val reenc = if (viaCodec) {
            SaveCodec.write(freshCopy(data), registry, cfg)
        } else {
            writeTextBytes(freshCopy(data), cfg)
        }
        if (expectSameReencode && !reenc.contentEquals(bytes)) {
            throw SaveVecFail("$id: text re-encode 与输入不一致 input=${sha256Hex(bytes)} reenc=${sha256Hex(reenc)}")
        }
        val back = SaveTextFormat.read(
            reenc, registry, kind, locale = NumberCulture.ROOT, segments = cfg.textExtensionSegments,
        )
        if (digestModel(back) != modelSha) throw SaveVecFail("$id: 再读模型 digest 不稳定")
        add(
            id, "read-text", tags, ref, sha256Hex(bytes), bytes.size.toLong(),
            if (viaCodec) "accept-codec-text" else "accept-text",
            "model_sha256=$modelSha;encoded_sha256=${sha256Hex(reenc)};encoded_size=${reenc.size}" +
                ";fileType=${data.fileType.name};binary=${SaveFormat.isBinaryContainer(bytes)}" +
                ";codecIsBinary=${SaveCodec.isBinary(bytes)}",
            anchor, note,
        )
    }

    fun rejectText(
        id: String, bytes: ByteArray, kind: SaveFileKind, expectPrefix: String, anchor: String, note: String,
        viaCodec: Boolean = false,
    ) {
        val ref = blob("$id.in", bytes)
        val msg = try {
            if (viaCodec) {
                SaveCodec.read(bytes, registry, kind, config = SaveConfig.DEFAULT)
            } else {
                SaveTextFormat.read(bytes, registry, kind, locale = NumberCulture.ROOT)
            }
            throw SaveVecFail("$id: 期望 SaveFormatException，实际被接受")
        } catch (e: SaveFormatException) {
            e.message ?: ""
        } catch (e: Throwable) {
            throw SaveVecFail("$id: 期望 SaveFormatException，实际 ${e.javaClass.name}: ${e.message}")
        }
        if (!msg.startsWith(expectPrefix)) {
            mismatches.add("MSG-MISMATCH\t$id\texpected=[$expectPrefix]\tactual=[$msg]")
        }
        val derived = textErrorAnchor(msg)
        if (derived != null && derived != anchor) {
            mismatches.add("ANCHOR-MISMATCH\t$id\thand=[$anchor]\tderived=[$derived]\tmsg=[$msg]")
        }
        add(
            id, if (viaCodec) "reject-codec-text" else "reject-text", "reject", ref,
            sha256Hex(bytes), bytes.size.toLong(), "reject-text",
            "error=SaveFormatException;message=${esc(msg)}", anchor, note,
        )
    }

    fun rejectTextWrite(id: String, data: SaveData, expectPrefix: String, anchor: String, note: String) {
        val modelKey = "model:$id"
        val canon = canonicalModel(data).toByteArray(Charsets.UTF_8)
        val msg = try {
            SaveTextFormat.write(data, registry)
            throw SaveVecFail("$id: 期望 SaveFormatException，实际写出成功")
        } catch (e: SaveFormatException) {
            e.message ?: ""
        } catch (e: Throwable) {
            throw SaveVecFail("$id: 期望 SaveFormatException，实际 ${e.javaClass.name}: ${e.message}")
        }
        if (!msg.startsWith(expectPrefix)) {
            mismatches.add("MSG-MISMATCH\t$id\texpected=[$expectPrefix]\tactual=[$msg]")
        }
        add(
            id, "reject-text-write", "reject", modelKey, sha256Hex(canon), canon.size.toLong(),
            "reject-text", "error=SaveFormatException;message=${esc(msg)}", anchor, note,
        )
    }

    // ----- stages -----

    fun stageBinaryAccepts() {
        val plainPayload = validNormalPayload(77L, "plain 中文")
        val plainBytes = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), plainPayload)
        val gzPayload = validNormalPayload(42L, "gz 中文")
        val gzBytes = cat(containerHeader(MAGIC_GZIP, SaveFormat.VERSION, 0), gzipBytes(gzPayload))
        val plainRef = blob("accept_plain_minimal.in", plainBytes)
        acceptBinary(
            "accept_plain_minimal", plainRef, plainBytes, "accept,binary,plain,minimal", anc(SF, 1341),
            "手拼头(plain,1808,0)+最小 NORMAL payload(0 角色/空 vars/EM) → SaveFormat.read 接受",
            expectCompressed = false,
        )
        val gzRef = blob("accept_gzip_minimal.in", gzBytes)
        acceptBinary(
            "accept_gzip_minimal", gzRef, gzBytes, "accept,binary,gzip,minimal", anc(SF, 1342),
            "手拼头(gzip,1808,0)+Java GZIPOutputStream(最小 NORMAL payload) → SaveFormat.read 解压接受",
            expectCompressed = true,
        )
    }

    fun stageBinaryWrites() {
        writeBinary("write_bin_normal_minimal_gzip", "normal_minimal", minimalNormal(), "write,binary,normal,minimal,gzip", "NORMAL 最小档，compressed=true")
        writeBinary("write_bin_normal_minimal_plain", "normal_minimal", minimalNormal(compressed = false), "write,binary,normal,minimal,plain", "NORMAL 最小档，compressed=false")
        writeBinary("write_bin_normal_empty_text", "normal_empty", minimalNormal(text = "", compressed = true, unique = 0L, script = 0L), "write,binary,normal,empty", "NORMAL 空 text/unique=0/script=0")
        writeBinary("write_bin_normal_full_gzip", "normal_full", normalFull(true), "write,binary,normal,full,gzip", "NORMAL 全类型条目（15 型+Separator 角色块+EM 段），gzip")
        writeBinary("write_bin_normal_full_plain", "normal_full", normalFull(false), "write,binary,normal,full,plain", "NORMAL 全类型条目，plain")
        writeBinary("write_bin_global_full", "global_full", globalFull(true), "write,binary,global,full", "GLOBAL 档（变量+EM，无角色块）")
        writeBinary("write_bin_var_full", "var_full", varFull(true), "write,binary,var,full", "VAR 档（只有顶层变量）")
        writeBinary("write_bin_charvar_full", "charvar_full", charvarFull(true), "write,binary,charvar,full", "CHARVAR 档（角色块含 Separator）")
    }

    fun stageCodec() {
        val cfgBin = SaveConfig(systemSaveInBinary = true)
        val data = minimalNormal(text = "codec 中文", compressed = false)
        val bytes = SaveCodec.write(data, registry, cfgBin)
        if (!SaveCodec.isBinary(bytes)) throw SaveVecFail("codec_write_normal_binary: isBinary 期望 true")
        val ref = blob("codec_write_normal_binary.encoded", bytes)
        val back = SaveCodec.read(bytes, registry, SaveFileKind.NORMAL)
        if (digestModel(back) != digestModel(data)) throw SaveVecFail("codec_write_normal_binary: 往返模型 digest 不符")
        val canon = canonicalModel(data).toByteArray(Charsets.UTF_8)
        add(
            "codec_write_normal_binary", "write-codec-binary", "codec,write,binary,plain",
            "model:normal_minimal", sha256Hex(canon), canon.size.toLong(), "accept-codec-binary",
            "encoded_sha256=${sha256Hex(bytes)};encoded_size=${bytes.size};decoded_model_sha256=${digestModel(back)}" +
                ";encoded_blob=$ref;compressed=${back.compressed};fileType=${back.fileType.name}",
            anc(CODEC, 77), "SaveCodec.write(77) 按 systemSaveInBinary=true → SaveFormat.writeTo",
        )
    }

    fun stageText() {
        val defaultCfg = SaveConfig.DEFAULT // newline "\n", UTF8, BOM, CLASSIC_6
        val crlfNoBom = SaveConfig(newline = "\r\n", writeBom = false)
        val cp932Crlf = SaveConfig(newline = "\r\n", charset = TextCharset.CP932, writeBom = false)
        val varsDefault = listOf(
            SaveEntry.IntValue("DAY", 5L),
            SaveEntry.IntValue("UINT", 77L),
            SaveEntry.StrValue("USTR", "用户😀"),
        )
        val baseBytes = writeText("write_text_normal_minimal", "text_normal_minimal", textModel(), defaultCfg, "write,text,normal,minimal,utf8,bom", "NORMAL 最小文本档：UTF8+BOM、LF")
        val varsBytes = writeText("write_text_normal_vars", "text_normal_vars", textModel(vars = varsDefault), defaultCfg, "write,text,normal,vars,user", "NORMAL 文本档含系统/用户 int+str 标量")
        val crlfBytes = writeText("write_text_normal_crlf_nobom", "text_normal_minimal", textModel(), crlfNoBom, "write,text,normal,crlf,utf8,nobom", "NORMAL 文本档：UTF8 无 BOM、CRLF")
        val cp932Model = textModel(text = "テスト二行目", vars = listOf(SaveEntry.IntValue("DAY", 2L)))
        val cp932Bytes = writeText("write_text_normal_cp932", "text_normal_cp932", cp932Model, cp932Crlf, "write,text,normal,cp932,crlf,nobom", "NORMAL 文本档：CP932 无 BOM、CRLF")
        val globalModel = SaveData(SaveFileKind.GLOBAL, 99L, 4981L, "", variables = listOf(SaveEntry.IntValue("GDAY", 12L), SaveEntry.IntValue("GINT", 3L)), compressed = false)
        writeText("write_text_global_minimal", "text_global_minimal", globalModel, defaultCfg, "write,text,global,minimal", "GLOBAL 文本档")

        acceptText("read_text_utf8_bom", baseBytes, SaveFileKind.NORMAL, defaultCfg, "read,text,normal,utf8,bom", false, true, anc(TF, 623), "文本格式 UTF8+BOM 自产字节回读")
        acceptText("read_text_crlf_nobom", crlfBytes, SaveFileKind.NORMAL, crlfNoBom, "read,text,normal,utf8,nobom,crlf", false, true, anc(TF, 623), "文本格式 UTF8 无 BOM + CRLF 回读")
        acceptText("read_text_vars", varsBytes, SaveFileKind.NORMAL, defaultCfg, "read,text,normal,vars,user", false, true, anc(TF, 623), "文本格式含用户 int/str 标量回读")
        acceptText("read_text_cp932", cp932Bytes, SaveFileKind.NORMAL, cp932Crlf, "read,text,normal,cp932", false, true, anc(TF, 623), "文本格式 CP932 自动检测回读")
        acceptText("codec_text_utf8_bom", baseBytes, SaveFileKind.NORMAL, defaultCfg, "read,codec,text,utf8,bom", true, true, anc(CODEC, 60), "SaveCodec.read 文本回落分支（isBinary=false）")
        acceptText("codec_text_cp932", cp932Bytes, SaveFileKind.NORMAL, cp932Crlf, "read,codec,text,cp932", true, true, anc(CODEC, 60), "SaveCodec.read 文本回落分支（CP932）")
    }

    fun stageTextRejects() {
        val base = writeTextBytes(textModel(), SaveConfig(writeBom = false))
        rejectText("reject_text_kind_var", base, SaveFileKind.VAR, "文本格式只支持 Normal / Global（实际 VAR）", anc(TF, 709), "文本格式读入 kind=VAR 被拒")
        rejectText("reject_text_kind_charvar", base, SaveFileKind.CHARVAR, "文本格式只支持 Normal / Global（实际 CHARVAR）", anc(TF, 709), "文本格式读入 kind=CHARVAR 被拒")
        rejectTextWrite("reject_text_write_var", varFull(false), "文本格式只支持 Normal / Global（实际 VAR）", anc(TF, 391), "文本格式写出 kind=VAR 被拒")
        rejectTextWrite("reject_text_write_charvar", charvarFull(false), "文本格式只支持 Normal / Global（实际 CHARVAR）", anc(TF, 391), "文本格式写出 kind=CHARVAR 被拒")
        rejectText("reject_text_bad_first_line", "abc\n".toByteArray(Charsets.UTF_8), SaveFileKind.NORMAL, "存档第 1 行的数字不合法", anc(TF, 1235), "首行非数字")
        rejectText("reject_text_truncated_after_text", "7\n4981\ntext".toByteArray(Charsets.UTF_8), SaveFileKind.NORMAL, "存档在读取字符串时意外结束", anc(TF, 1228), "NORMAL 文本档写 text 后直接 EOF（缺角色数行）")
        val lines = String(base, Charsets.UTF_8).split("\n").toMutableList()
        val idx = lines.indexOf(SaveTextFormat.EMU_START)
        if (idx < 0) throw SaveVecFail("reject_text_bad_ext_pair: 基础文本档没有 EMU_START 标记")
        lines.add(idx + 1, "bogus-no-colon")
        val mutated = lines.joinToString("\n").toByteArray(Charsets.UTF_8)
        rejectText("reject_text_bad_ext_pair", mutated, SaveFileKind.NORMAL, "扩展行的键值格式不正确：\"bogus-no-colon\"", anc(TF, 1341), "系统扩展段第一行不是 key=value")
    }

    fun stageFallbacks() {
        val defaultCfg = SaveConfig.DEFAULT
        val validText = writeTextBytes(textModel(), defaultCfg)
        val v1807 = containerHeader(MAGIC_PLAIN, 1807, 0)
        val badAscii = "not a save at all\n".toByteArray(Charsets.UTF_8)
        // version!=1808 的容器壳不判二进制 → SaveCodec 落文本分支 → 文本读失败
        rejectText(
            "fallback_version_1807_text", v1807, SaveFileKind.NORMAL, "存档第 1 行的数字不合法",
            anc(TF, 1235), "头(plain,1807,0)：isBinary=false → 文本回落读失败（非版本错）", viaCodec = true,
        )
        rejectText(
            "fallback_bad_magic_text", badAscii, SaveFileKind.NORMAL, "存档第 1 行的数字不合法",
            anc(TF, 1235), "ASCII 非存档：isBinary=false → 文本回落首行数字失败", viaCodec = true,
        )
        add(
            "fallback_isbinary_probe", "probe", "probe,isbinary", "probe:none", sha256Hex(validText),
            validText.size.toLong(), "info",
            "textIsBinary=${SaveCodec.isBinary(validText)};v1807IsBinary=${SaveCodec.isBinary(v1807)}",
            anc(CODEC, 51), "SaveCodec.isBinary 判据 = 魔数+1808 容器壳（文本档/1807 档均 false）",
        )
    }

    fun stageBinaryRejects() {
        val empty = ByteArray(0)
        rejectBinary("reject_container_0_bytes", "reject,container,len", empty, "文件长度 0 < 16", anc(SF, 1342), "空文件")
        val b15 = ByteArray(15) { 1 }
        rejectBinary("reject_container_15_bytes", "reject,container,len", b15, "文件长度 15 < 16", anc(SF, 1342), "15 字节短头")
        val badMagic = containerHeader(0x1122334455667788L, SaveFormat.VERSION, 0)
        rejectBinary("reject_container_bad_magic", "reject,container,magic", badMagic, "魔数不符：", anc(SF, 1345), "16 字节合法长度但魔数不符")
        val v1807 = containerHeader(MAGIC_PLAIN, 1807, 0)
        rejectBinary("reject_container_version_1807", "reject,container,version", v1807, "不支持的存档版本 1807（只认 1808）", anc(SF, 1348), "版本 1807 被拒（二进制 entry 不走文本回落）")
        val v1809 = containerHeader(MAGIC_GZIP, 1809, 0)
        rejectBinary("reject_container_version_1809_gzip", "reject,container,version,gzip", v1809, "不支持的存档版本 1809（只认 1808）", anc(SF, 1348), "gzip 魔数但版本 1809")
        val tableHuge = containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 1000001)
        rejectBinary("reject_container_table_count_huge", "reject,container,table", tableHuge, "校验表条数异常：1000001", anc(SF, 1365), "校验表条数 > 1_000_000")
        val tableOob = cat(i64le(MAGIC_PLAIN), i32le(SaveFormat.VERSION), i32le(100))
        rejectBinary("reject_container_table_oob", "reject,container,table", tableOob, "校验表越界", anc(SF, 1367), "声明 100 条校验表但文件只有 16 字节")

        val gzGarbage = cat(containerHeader(MAGIC_GZIP, SaveFormat.VERSION, 0), byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09))
        rejectBinary("reject_gzip_garbage", "reject,container,gzip", gzGarbage, "", anc(SF, 1427), "gzip 魔数 + 非 gzip 正文（消息由压缩端口透传）")
        val gzEmpty = containerHeader(MAGIC_GZIP, SaveFormat.VERSION, 0)
        rejectBinary("reject_gzip_no_body", "reject,container,gzip", gzEmpty, "", anc(SF, 1427), "gzip 魔数 + 0 字节正文")
        val validGz = gzipBytes(validNormalPayload(1L, "x"))
        val gzTrunc = validGz.copyOfRange(0, validGz.size - 12)
        rejectBinary("reject_gzip_truncated_trailer", "reject,container,gzip", cat(containerHeader(MAGIC_GZIP, SaveFormat.VERSION, 0), gzTrunc), "", anc(SF, 1427), "gzip 正文缺尾部 12 字节（ISIZE/CRC 截断）")

        rejectBinary("reject_payload_empty", "reject,payload", cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), empty), "payload 截断（偏移 0）", anc(SF, 1602), "容器壳合法但 payload 0 字节")
        rejectBinary("reject_payload_truncated_after_type", "reject,payload", cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), byteArrayOf(0)), "payload 截断（偏移 1 需要 8 字节）", anc(SF, 1742), "payload 只有 type 字节，uniqueCode 缺 7 字节")
        val type4 = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), byteArrayOf(4))
        rejectBinary("reject_type_code_4", "reject,payload,type", type4, "非法的存档类别字节 4（期望 0..3）", anc(SF, 248), "typeCode=4 超 0..3")
        val typeGz = cat(containerHeader(MAGIC_GZIP, SaveFormat.VERSION, 0), gzipBytes(byteArrayOf(4)))
        rejectBinary("reject_gzip_type_code_4", "reject,payload,type,gzip", typeGz, "非法的存档类别字节 4（期望 0..3）", anc(SF, 248), "gzip 解出后 typeCode=4")

        val head = cat(byteArrayOf(0), i64le(1L), i64le(4981L))
        val strLenOob = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), head, s7(1000))
        rejectBinary("reject_string_len_oob", "reject,payload,string", strLenOob, "字符串长度 1000 越界（偏移 19，剩余 0）", anc(SF, 1666), "text 的 7-bit 长度声明 1000 但正文 0 字节")
        val strOdd = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), head, s7(1), byteArrayOf(0x41))
        rejectBinary("reject_string_odd_len", "reject,payload,string", strOdd, "UTF-16 字符串字节数为奇数：1", anc(SF, 1668), "text 长度 1 字节（奇数）")
        val s7TooLong = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), head, byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00))
        rejectBinary("reject_s7_prefix_too_long", "reject,payload,string", s7TooLong, "7-bit 长度前缀过长", anc(SF, 1700), "7-bit 前缀 6 字节（移位 > 28）")

        val p0 = payloadHead(0, 1L, 4981L, "")
        val charaNeg = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(-1L))
        rejectBinary("reject_chara_count_negative", "reject,chara", charaNeg, "角色数异常：-1", anc(SF, 738), "NORMAL 角色数 -1")
        val charaHuge = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(1000001L))
        rejectBinary("reject_chara_count_over_max", "reject,chara", charaHuge, "角色数异常：1000001", anc(SF, 738), "NORMAL 角色数 1_000_001 > MAX_CHARA")
        val charaTrunc = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(1L))
        rejectBinary("reject_chara_block_truncated", "reject,chara", charaTrunc, "角色块在 EOC 前截断（偏移 26）", anc(SF, 776), "角色数 1 但块在 EOC 前 EOF")
        val varsMissingEof = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L))
        rejectBinary("reject_variables_missing_eof", "reject,vars,truncate", varsMissingEof, "变量块/EM 块在 EOF 前截断（偏移 26）", anc(SF, 895), "0 角色后变量块直接 EOF（缺 0xFF）")
        val varsSep = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), byteArrayOf(0xFD.toByte()))
        rejectBinary("reject_variables_separator_tag", "reject,vars,separator", varsSep, "变量块/EM 块里出现 Separator(0xFD)", anc(SF, 902), "顶层变量块出现 0xFD")
        val varsEoc = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), byteArrayOf(0xFE.toByte()))
        rejectBinary("reject_variables_eoc_tag", "reject,vars,eoc", varsEoc, "变量块/EM 块里出现 EOC(0xFE)", anc(SF, 902), "顶层变量块出现 0xFE")
        val emSep = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), byteArrayOf(0xFF.toByte(), 0xFD.toByte()))
        rejectBinary("reject_em_separator_tag", "reject,em,separator", emSep, "变量块/EM 块里出现 Separator(0xFD)", anc(SF, 902), "EM 块出现 0xFD")

        val unknownTag = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(127, "K"), byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
        rejectBinary("reject_unknown_tag_127", "reject,payload,unknown-tag", unknownTag, "未知的条目类型字节 127（变量 K，偏移 ", anc(SF, 1241), "变量块出现 TAG=127（未知段/未知类型字节）")
        val emUnknownTag = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), byteArrayOf(0xFF.toByte()), tagEntry(127, "K"), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_em_unknown_tag_127", "reject,em,unknown-tag", emUnknownTag, "未知的条目类型字节 127（变量 K，偏移 ", anc(SF, 1241), "EM 块出现 TAG=127")
        val varint211 = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(0, "K", byteArrayOf(211.toByte())), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_varint_tag_211", "reject,intvalue,varint", varint211, "非法变长整数标签 211（偏移 ", anc(SF, 1650), "IntValue 变长整数首字节 211")
        val int1BadIntTag = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(1, "A", cat(i32le(2), byteArrayOf(211.toByte()))), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_int1_value_tag_211", "reject,intarray,varint", int1BadIntTag, "非法整数值标签 211（偏移 ", anc(SF, 1659), "Int1D 元素首字节 211")
        val int1LenNeg = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(1, "A", i32le(-1)), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_int1_length_negative", "reject,intarray,length", int1LenNeg, "数组长度异常：-1（偏移 ", anc(SF, 1707), "Int1D 长度 -1")
        val int1LenHuge = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(1, "A", i32le(16000001)), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_int1_length_over_max", "reject,intarray,length", int1LenHuge, "数组长度异常：16000001（偏移 ", anc(SF, 1707), "Int1D 长度 16_000_001 > MAX_ARRAY_ELEMENTS=16_000_000")
        val int1Overflow = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(1, "A", cat(i32le(2), byteArrayOf(1, 2, 3))), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_int1_elements_overflow_declared", "reject,intarray,overflow", int1Overflow, "Int1D A 的元素数超过声明的 2", anc(SF, 1059), "Int1D n=2 但写入 3 个元素")
        val int1JumpOob = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(1, "A", cat(i32le(4), byteArrayOf(0xF0.toByte()), varIntEnc(5))), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_int1_zero_run_oob", "reject,intarray,jump", int1JumpOob, "Int1D A 的下标跳转到 5，超出 0..3", anc(SF, 1019), "Int1D 0xF0 游程跳到 5 越界（n=4）")
        val int2EntryCap = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(2, "A", cat(i32le(8388609), i32le(1))), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_int2_entry_bytes_cap", "reject,intarray,cap", int2EntryCap, "Int2D A 声明维度 8388609×1，元素数超过单条目上限", anc(SF, 981), "Int2D 8388609x1：单条目 8 字节/元素超 64MiB 上限")
        val mapCountHuge = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(32, "M", i32le(16000001)), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_map_count_over_max", "reject,map,length", mapCountHuge, "数组长度异常：16000001（偏移 ", anc(SF, 1707), "Map 计数超 MAX_ARRAY_ELEMENTS")
        val str1BadTag = cat(containerHeader(MAGIC_PLAIN, SaveFormat.VERSION, 0), p0, i64le(0L), tagEntry(17, "A", cat(i32le(2), byteArrayOf(0x05))), byteArrayOf(0xFF.toByte()))
        rejectBinary("reject_str1_illegal_tag", "reject,strarray,label", str1BadTag, "Str1D A 的非法标签 5", anc(SF, 1160), "Str1D 元素标签 0x05（非 D8/F0/FF）")
    }

    // ----- output -----

    fun finish(out: PrintStream) {
        val sb = StringBuilder()
        sb.append("# kotera kernel-vectors save manifest v1 (WAVE-18 K0-SAVE-ORACLE)\n")
        sb.append("# truth = Kotlin core-vm SaveFormat/SaveTextFormat/SaveCodec driven by\n")
        sb.append("#   core-vm-testkit com.kotera.port.kernel.SaveVectorsCapture; do not hand-edit.\n")
        sb.append("# input: blob:<out-dir-relative> | file:<repo-relative> | model:<name> (input_sha256 = sha256 of canonical model text)\n")
        sb.append("# outcome: accept-binary | accept-text | accept-codec-text | accept-codec-binary | accept-peek | accept-peek-header | reject-binary | reject-text | info\n")
        sb.append("# anchor: repo-relative Kotlin file:line owning the behaviour\n")
        sb.append("# fields: vector_id\\tclass\\ttags\\tinput\\tinput_sha256\\tinput_size\\toutcome\\tresult\\tanchor\\tnote\n")
        for (r in rows) {
            sb.append(r.id).append('\t')
                .append(r.cls).append('\t')
                .append(r.tags).append('\t')
                .append(r.input).append('\t')
                .append(r.inputSha).append('\t')
                .append(r.inputSize).append('\t')
                .append(r.outcome).append('\t')
                .append(oneLine(r.result)).append('\t')
                .append(r.anchor).append('\t')
                .append(r.note).append('\n')
        }
        Files.write(dir.resolve("manifest.tsv"), sb.toString().toByteArray(Charsets.UTF_8))
        Files.write(dir.resolve("save03.decode.tsv"), (decodeRows.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
        out.println("save-oracle: wrote ${rows.size} manifest rows, ${decodeRows.size - 5} decode rows -> $dir")
        val counts = rows.groupingBy { it.outcome }.eachCount().toSortedMap()
        out.println("save-oracle: outcomes=$counts")
        if (mismatches.isNotEmpty()) {
            for (m in mismatches) out.println("save-oracle: $m")
            throw SaveVecFail("${mismatches.size} expectation mismatch(es); see MSG-MISMATCH lines above")
        }
    }
}

object SaveVectorsCapture {

    @JvmStatic
    fun main(args: Array<String>) {
        val rc = run(args)
        if (rc != 0) kotlin.system.exitProcess(rc)
    }

    @JvmStatic
    fun run(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        var outDir: Path? = null
        var save03: Path? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--out-dir" -> {
                    i++
                    if (i >= args.size) {
                        err.println("save-oracle: --out-dir needs a path")
                        return 2
                    }
                    outDir = Paths.get(args[i])
                }
                "--save03" -> {
                    i++
                    if (i >= args.size) {
                        err.println("save-oracle: --save03 needs a path")
                        return 2
                    }
                    save03 = Paths.get(args[i])
                }
                else -> {
                    err.println("save-oracle: unknown argument ${args[i]}")
                    return 2
                }
            }
            i++
        }
        val dir = outDir ?: Paths.get("fixtures/kernel-vectors/save")
        val realSave = save03 ?: Paths.get("fixtures/saves/save03.sav")
        if (!Files.isRegularFile(realSave)) {
            err.println("save-oracle: missing real save $realSave")
            return 2
        }
        return try {
            val gen = Gen(dir, realSave)
            gen.prepare()
            gen.stageReal()
            gen.stageBinaryAccepts()
            gen.stageBinaryWrites()
            gen.stageCodec()
            gen.stageText()
            gen.stageTextRejects()
            gen.stageFallbacks()
            gen.stageBinaryRejects()
            gen.finish(out)
            0
        } catch (e: SaveVecFail) {
            err.println("save-oracle: FAILED: ${e.message}")
            1
        } catch (e: Throwable) {
            err.println("save-oracle: FAILED: ${e.javaClass.name}: ${e.message}")
            e.printStackTrace(err)
            1
        }
    }
}

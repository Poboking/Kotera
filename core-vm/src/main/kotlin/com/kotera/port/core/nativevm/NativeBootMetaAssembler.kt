package com.kotera.port.core.nativevm

import com.kotera.port.core.loader.BootMetadata

/** 把原生解析出的 43 槽数组束装配成与 `BootMetaCodec` 逐字段等值的 [BootMetadata]。 */
@Suppress("UNCHECKED_CAST")
internal object NativeBootMetaAssembler {
    fun assemble(raw: Array<Any>): BootMetadata {
        val header = raw[META_SLOT_HEADER] as IntArray
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val vals = NativeBootMetaExprReader.buildNodes(raw)
        val shaId = header[META_HEAD_SHA]
        return BootMetadata(
            labels = NativeBootMetaTables.readLabels(raw),
            dataSections = NativeBootMetaTables.readDataSections(raw, vals),
            globalDims = NativeBootMetaTables.readGlobalDims(raw),
            privateDims = NativeBootMetaPrivateDimReader.read(raw),
            functions = NativeBootMetaTables.readFunctions(raw),
            fileByKey = NativeBootMetaTables.readFiles(raw),
            dimParseConfig = NativeBootMetaTables.readDimParseConfig(raw),
            engineTag = strings[header[META_HEAD_ENGINE]],
            programSha256 = if (shaId < 0) null else strings[shaId],
            loadWarnings = NativeBootMetaTables.readLoadWarnings(raw),
            paramDefaults = NativeBootMetaTables.readParamDefaults(raw, vals),
            methodTypes = NativeBootMetaTables.readMethodTypes(raw),
        )
    }
}

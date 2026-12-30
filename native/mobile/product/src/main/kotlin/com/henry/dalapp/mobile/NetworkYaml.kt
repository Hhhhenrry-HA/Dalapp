package com.henry.dalapp.mobile

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.json.JSONObject

// Decode only; Rust selects the allowed document fields and validates each outbound.
internal object NetworkYaml : NativeBinding.YamlCodec {
    override fun decode(source: ByteArray): ByteArray {
        val options = LoaderOptions().apply {
            codePointLimit = 1_048_576
            maxAliasesForCollections = 0
            nestingDepthLimit = 16
            isAllowDuplicateKeys = false
        }
        val doc = Yaml(SafeConstructor(options)).load<Any>(source.decodeToString()) as Map<*, *>
        return JSONObject(doc).toString().encodeToByteArray()
    }
}

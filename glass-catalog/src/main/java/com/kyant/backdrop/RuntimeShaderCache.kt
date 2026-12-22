package com.kyant.backdrop

import org.intellij.lang.annotations.Language

sealed interface RuntimeShaderCache {

    fun obtainRuntimeShader(key: String, @Language("AGSL") string: String): RuntimeShader
}

internal class RuntimeShaderCacheImpl : RuntimeShaderCache {

    // Bounded LRU: effect scopes may key by parameters, so an unbounded map
    // would retain a RuntimeShader (and its compiled AGSL) for every value seen
    // in a session. Synchronized because shader lookup can run from both the
    // UI thread and RenderThread-adjacent composition callbacks.
    private val runtimeShaders = object : LinkedHashMap<String, RuntimeShader>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RuntimeShader>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    override fun obtainRuntimeShader(key: String, string: String): RuntimeShader {
        return runtimeShaders.getOrPut(key) { RuntimeShader(string) }
    }

    @Synchronized
    fun clear() {
        runtimeShaders.clear()
    }

    private companion object {
        const val MAX_ENTRIES = 64
    }
}

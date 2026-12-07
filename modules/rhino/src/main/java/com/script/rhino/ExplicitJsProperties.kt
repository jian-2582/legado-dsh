package com.script.rhino

/** Host properties available by explicit access, excluded from unqualified scope lookup. */
interface ExplicitJsProperties {
    fun isExplicitJsProperty(name: String): Boolean
}

package io.legado.app.data.entities.rule

/**
 * 发现分类
 *
 * 支持嵌套：`exploreUrl` 里用 `>` 前缀（`>` 一级子类、`>>` 二级）或 JSON 的
 * `children` 字段生成 [children]；老书源没有子级时该字段为 null，行为与以前一致。
 */
data class ExploreKind(
    val title: String = "",
    val url: String? = null,
    val type: String = "url",
    val action: String? = null,
    val chars: Array<String?>? = null,
    val default: String? = null,
    var viewName: String? = null,
    val style: FlexChildStyle? = null,
    /** 子分类。纯文本用 `>` 前缀，脚本可直接返回带 children 的 JSON。 */
    val children: List<ExploreKind>? = null
) {

    @Suppress("ConstPropertyName")
    object Type {

        const val url = "url"
        const val text = "text"
        const val button = "button"
        const val toggle = "toggle"
        const val select = "select"

        /** 纯分组：自身没有 url，点开显示子分类。 */
        const val group = "group"

    }

    /**
     * 是否按「分组」渲染。
     *
     * 只看有没有子级，不看 [type]：老书源 children 恒为 null，所以恒 false，
     * 渲染路径与加这个字段之前完全一致。
     */
    val isGroup: Boolean
        get() = !children.isNullOrEmpty()

    fun style(): FlexChildStyle {
        return style ?: FlexChildStyle.defaultStyle
    }

    override fun equals(other: Any?): Boolean {
        if (other is ExploreKind) {
            return other.title == title
                    && other.type == type
                    && other.url == url
                    && other.action == action
                    && other.default == default
                    && other.children == children
        }
        return false
    }

    override fun hashCode(): Int {
        var result = title.hashCode() + type.hashCode()
        result = 31 * result + (url?.hashCode() ?: 0)
        result = 31 * result + (action?.hashCode() ?: 0)
        result = 31 * result + (default?.hashCode() ?: 0)
        result = 31 * result + (children?.hashCode() ?: 0)
        return result
    }

}

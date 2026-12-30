package dev.cathode.bridge.accessibility

import java.util.concurrent.ConcurrentHashMap

object RoleMapper {

    private const val MAX_CACHE_SIZE = 256
    private val baseRoleCache = ConcurrentHashMap<String, String>(64)

    fun mapRole(
        className: CharSequence?,
        isCheckable: Boolean = false,
        isEditable: Boolean = false,
    ): String {
        val raw = className?.toString()
        val cachedBase = if (raw.isNullOrEmpty()) {
            "view"
        } else {
            baseRoleCache[raw] ?: computeBaseRole(raw).also { computed ->
                if (baseRoleCache.size < MAX_CACHE_SIZE) {
                    baseRoleCache[raw] = computed
                }
            }
        }

        if (isEditable || cachedBase == "textbox") return "textbox"
        if (isCheckable && cachedBase == "text") return "checkbox"
        return cachedBase
    }

    private fun computeBaseRole(raw: String): String {
        val simple = raw.trim().substringAfterLast('.').lowercase()
        if (simple.contains("edittext")) return "textbox"
        return when {
            simple == "button" || simple == "imagebutton" || simple.endsWith("button") -> {
                when {
                    simple.contains("radio") -> "radio"
                    simple.contains("toggle") || simple.contains("switch") -> "switch"
                    simple.contains("check") -> "checkbox"
                    else -> "button"
                }
            }
            simple.contains("checkbox") || simple.contains("checkedtextview") -> "checkbox"
            simple.contains("switch") -> "switch"
            simple.contains("radiobutton") -> "radio"
            simple.contains("seekbar") || simple.contains("slider") -> "slider"
            simple.contains("progressbar") -> "progressbar"
            simple.contains("webview") -> "webview"
            simple.contains("tabwidget") || simple.contains("tablayout") -> "tablist"
            simple.contains("recyclerview") ||
                simple.contains("listview") ||
                simple.contains("gridview") ||
                simple.contains("horizontalgridview") ||
                simple.contains("verticalgridview") -> "list"
            simple.contains("scrollview") -> "scroll"
            simple.contains("imageview") -> "image"
            simple.contains("textview") -> "text"
            simple.contains("layout") ||
                simple.contains("viewgroup") ||
                simple.contains("cardview") ||
                simple.contains("pager") -> "container"
            simple.isNotEmpty() -> simple
            else -> "view"
        }
    }
}

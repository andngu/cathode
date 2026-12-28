package dev.cathode.bridge.accessibility

object RoleMapper {

    fun mapRole(
        className: CharSequence?,
        isCheckable: Boolean = false,
        isEditable: Boolean = false,
    ): String {
        val raw = className?.toString()?.trim().orEmpty()
        val simple = raw.substringAfterLast('.').lowercase()

        if (isEditable || simple.contains("edittext")) return "textbox"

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
            simple.contains("textview") -> if (isCheckable) "checkbox" else "text"
            simple.contains("layout") ||
                simple.contains("viewgroup") ||
                simple.contains("cardview") ||
                simple.contains("pager") -> "container"
            simple.isNotEmpty() -> simple
            else -> "view"
        }
    }
}

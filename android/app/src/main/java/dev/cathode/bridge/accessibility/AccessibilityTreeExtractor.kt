package dev.cathode.bridge.accessibility

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import dev.cathode.bridge.model.TreeNodeDto

/**
 * Extracts a bounded flat accessibility node snapshot from an Android TV window root,
 * carefully managing [AccessibilityNodeInfo] ownership so discarded nodes are recycled
 * immediately and retained nodes are handed off cleanly to [NodeRegistry].
 */
object AccessibilityTreeExtractor {

    const val MAX_NODES = NodeRegistry.DEFAULT_MAX_NODES
    const val MAX_DEPTH = 32
    const val MAX_LABEL_LENGTH = 512
    private const val DESCENDANT_LABEL_DEPTH = 4
    private const val DESCENDANT_LABEL_MAX_SNIPPETS = 4

    fun extract(root: AccessibilityNodeInfo?, registry: NodeRegistry, focusOnly: Boolean = false): List<TreeNodeDto> {
        if (root == null) {
            registry.invalidate()
            return emptyList()
        }

        val collected = ArrayList<PendingSnapshotNode>(64)
        val visited = WalkBudget()

        try {
            traverse(
                node = root,
                depth = 0,
                visited = visited,
                collected = collected,
                focusOnly = focusOnly,
                labels = ArrayList(),
            )
        } catch (_: Exception) {
            // If traversal fails mid-way, keep any valid nodes collected so far.
        }

        return registry.replaceSnapshot(collected)
    }

    // Only original text contributes to a parent label, never synthesized labels.
    internal class DescendantLabel(private val depth: Int) {
        private val snippets = ArrayList<String>(DESCENDANT_LABEL_MAX_SNIPPETS)

        fun accepts(childDepth: Int): Boolean =
            childDepth - depth in 1..DESCENDANT_LABEL_DEPTH && snippets.size < DESCENDANT_LABEL_MAX_SNIPPETS

        fun visit(childDepth: Int, text: String) {
            if (accepts(childDepth) && text.isNotEmpty() && text !in snippets) {
                snippets.add(text)
            }
        }

        fun value(): String = cleanText(snippets.joinToString(" • "))
    }

    // Android 30–32 can reuse recycled objects for later siblings. Only the
    // current path identifies cycles, while the total visit budget stays fixed.
    internal class WalkBudget {
        private val path = java.util.IdentityHashMap<Any, Boolean>()
        private var count = 0
        // The final retained card can still need a label at the output cap.
        // Bound this lookahead separately from the main traversal.
        private var labelVisits = 0
        val labelsExhausted get() = labelVisits >= MAX_NODES * 4
        fun enterLabel(node: Any): Boolean {
            if (labelsExhausted || path.put(node, true) != null) return false
            labelVisits++
            return true
        }

        fun isActive(node: Any) = path.containsKey(node)

        val exhausted get() = count >= MAX_NODES * 4

        fun enter(node: Any): Boolean {
            if (path.put(node, true) != null) return false
            count++
            return true
        }

        fun leave(node: Any) {
            path.remove(node)
        }
    }

    // Android only batches a bounded number of descendants per request. On a
    // cache miss beyond the root batch, fetch the next subtree in traversal order.
    // Some providers reject prefetch or return null even for a valid child.
    private fun childOf(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? =
        readChild(
            prefetched = {
                if (Build.VERSION.SDK_INT < 33) null else node.getChild(
                    index,
                    AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST or
                        AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE,
                )
            },
            ordinary = { node.getChild(index) },
        )

    internal inline fun <T : Any> readChild(prefetched: () -> T?, ordinary: () -> T?): T? {
        try {
            prefetched()?.let { return it }
        } catch (_: Exception) {
            // Retry with the ordinary lookup below.
        }
        return try {
            ordinary()
        } catch (_: Exception) {
            null
        }
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: WalkBudget,
        collected: MutableList<PendingSnapshotNode>,
        labels: MutableList<DescendantLabel>,
        focusOnly: Boolean = false,
    ) {
        if (depth > MAX_DEPTH || collected.size >= MAX_NODES || visited.exhausted) {
            // Preserve labels on the last retained card even when its children lie
            // beyond the output limit. Label-only reads never retain handles.
            visitLabelOnly(node, depth, labels, visited)
            return
        }

        // A cyclic provider may return the very same object as an ancestor.
        // Its original owner is still using it, so do not recycle it here.
        if (!visited.enter(node)) return

        val label = extractOwnLabel(node)
        for (ancestor in labels) ancestor.visit(depth, label)
        val needsChildLabel = !node.isPassword && label.isEmpty() && (node.isClickable || node.isFocusable)
        val childCount = if (focusOnly && !needsChildLabel) 0 else try {
            node.childCount.coerceIn(0, MAX_NODES)
        } catch (_: Exception) {
            0
        }

        val clickable = node.isClickable
        val focusable = node.isFocusable
        val focused = node.isFocused
        val visible = node.isVisibleToUser

        val shouldInclude = clickable || focusable || focused || label.isNotEmpty()
        var retained = false

        if (shouldInclude && collected.size < MAX_NODES) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val role = RoleMapper.mapRole(
                className = node.className,
                isCheckable = node.isCheckable,
                isEditable = node.isEditable,
            )
            val range = node.rangeInfo?.let { ri ->
                if (ri.min.isFinite() && ri.max.isFinite() && ri.current.isFinite()) {
                    listOf(ri.min, ri.max, ri.current)
                } else {
                    null
                }
            }
            val dto = TreeNodeDto(
                id = "",
                label = label,
                role = role,
                clickable = clickable,
                focusable = focusable,
                focused = focused,
                visible = visible,
                bounds = listOf(rect.left, rect.top, rect.right, rect.bottom),
                range = range,
            )
            collected.add(
                PendingSnapshotNode(
                    dtoWithoutId = dto,
                    handle = AndroidAccessibilityNodeHandle(node),
                    expectedWindowId = node.windowId,
                ),
            )
            retained = true
        }

        val index = collected.lastIndex
        val pending = if (needsChildLabel) DescendantLabel(depth) else null
        if (pending != null) labels.add(pending)
        for (i in 0 until childCount) {
            val labelOnly = focusOnly || depth >= MAX_DEPTH || collected.size >= MAX_NODES || visited.exhausted
            if (labelOnly && (visited.labelsExhausted || labels.none { it.accepts(depth + 1) })) break
            val child = childOf(node, i) ?: continue
            if (labelOnly) {
                visitLabelOnly(child, depth + 1, labels, visited)
                continue
            }
            traverse(
                node = child,
                depth = depth + 1,
                visited = visited,
                collected = collected,
                labels = labels,
            )
        }

        if (pending != null) {
            labels.removeAt(labels.lastIndex)
            val entry = collected[index]
            collected[index] = entry.copy(dtoWithoutId = entry.dtoWithoutId.copy(label = pending.value()))
        }
        visited.leave(node)
        if (!retained) {
            AndroidAccessibilityNodeHandle.safeRecycle(node)
        }
    }

    private fun extractOwnLabel(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return ""
        val candidates = ArrayList<CharSequence?>(5)
        candidates.add(node.contentDescription)
        candidates.add(node.text)
        candidates.add(node.stateDescription)
        candidates.add(node.hintText)
        candidates.add(node.tooltipText)
        for (candidate in candidates) {
            val cleaned = cleanText(candidate)
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private fun visitLabelOnly(
        node: AccessibilityNodeInfo,
        depth: Int,
        labels: List<DescendantLabel>,
        visited: WalkBudget,
    ) {
        if (!visited.enterLabel(node)) {
            if (!visited.isActive(node)) AndroidAccessibilityNodeHandle.safeRecycle(node)
            return
        }
        try {
            if (labels.none { it.accepts(depth) }) return
            val text = extractOwnLabel(node)
            for (ancestor in labels) ancestor.visit(depth, text)
            if (labels.none { it.accepts(depth + 1) }) return
            val count = try {
                node.childCount.coerceIn(0, MAX_NODES)
            } catch (_: Exception) {
                return
            }
            for (i in 0 until count) {
                if (visited.labelsExhausted || labels.none { it.accepts(depth + 1) }) break
                val child = childOf(node, i)
                if (child != null) visitLabelOnly(child, depth + 1, labels, visited)
            }
        } finally {
            visited.leave(node)
            AndroidAccessibilityNodeHandle.safeRecycle(node)
        }
    }

    internal fun cleanText(raw: CharSequence?): String {
        if (raw == null) return ""
        val collapsed = raw.toString().trim().replace(WHITESPACE_REGEX, " ")
        return if (collapsed.length <= MAX_LABEL_LENGTH) {
            collapsed
        } else {
            collapsed.substring(0, MAX_LABEL_LENGTH)
        }
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
}

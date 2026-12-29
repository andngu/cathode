package dev.cathode.bridge.accessibility

import android.graphics.Rect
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
        val visited = HashSet<Int>(128)

        try {
            traverse(
                node = root,
                depth = 0,
                visited = visited,
                collected = collected,
                focusOnly = focusOnly,
            )
        } catch (_: Exception) {
            // If traversal fails mid-way, keep any valid nodes collected so far.
        }

        return registry.replaceSnapshot(collected)
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: MutableSet<Int>,
        collected: MutableList<PendingSnapshotNode>,
        focusOnly: Boolean = false,
    ) {
        if (depth > MAX_DEPTH || collected.size >= MAX_NODES || visited.size >= MAX_NODES * 4) {
            AndroidAccessibilityNodeHandle.safeRecycle(node)
            return
        }

        // Prevent cycles in buggy custom accessibility providers.
        val identity = System.identityHashCode(node)
        if (!visited.add(identity)) {
            AndroidAccessibilityNodeHandle.safeRecycle(node)
            return
        }

        var label = extractOwnLabel(node)
        val needsChildLabel = !node.isPassword && label.isEmpty() && (node.isClickable || node.isFocusable)
        val childCount = if (focusOnly && !needsChildLabel) 0 else try {
            node.childCount.coerceIn(0, MAX_NODES)
        } catch (_: Exception) {
            0
        }

        val children = ArrayList<AccessibilityNodeInfo>(childCount)
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            }
            if (child != null) {
                children.add(child)
            }
        }

        val clickable = node.isClickable
        val focusable = node.isFocusable
        val focused = node.isFocused
        val visible = node.isVisibleToUser

        if (needsChildLabel) {
            // On Google TV Leanback/Compose cards, titles are frequently on child TextViews
            // inside a clickable/focusable container.
            label = extractDescendantLabel(children, DESCENDANT_LABEL_DEPTH)
        }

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

        for (child in children) {
            if (focusOnly) {
                AndroidAccessibilityNodeHandle.safeRecycle(child)
                continue
            }
            traverse(
                node = child,
                depth = depth + 1,
                visited = visited,
                collected = collected,
            )
        }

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

    private fun extractDescendantLabel(
        directChildren: List<AccessibilityNodeInfo>,
        maxDepth: Int,
    ): String {
        val snippets = ArrayList<String>(DESCENDANT_LABEL_MAX_SNIPPETS)
        fun collectFrom(nodes: List<AccessibilityNodeInfo>, remainingDepth: Int, owned: Boolean) {
            for (child in nodes) {
                if (snippets.size >= DESCENDANT_LABEL_MAX_SNIPPETS) {
                    if (owned) AndroidAccessibilityNodeHandle.safeRecycle(child)
                    continue
                }
                val own = extractOwnLabel(child)
                if (own.isNotEmpty() && own !in snippets) {
                    snippets.add(own)
                }
                if (remainingDepth > 1 && snippets.size < DESCENDANT_LABEL_MAX_SNIPPETS) {
                    val grandCount = try {
                        child.childCount.coerceIn(0, MAX_NODES)
                    } catch (_: Exception) {
                        0
                    }
                    val grandChildren = ArrayList<AccessibilityNodeInfo>(grandCount)
                    for (i in 0 until grandCount) {
                        val gc = try {
                            child.getChild(i)
                        } catch (_: Exception) {
                            null
                        }
                        if (gc != null) grandChildren.add(gc)
                    }
                    collectFrom(grandChildren, remainingDepth - 1, owned = true)
                }
                if (owned) {
                    AndroidAccessibilityNodeHandle.safeRecycle(child)
                }
            }
        }

        collectFrom(directChildren, maxDepth, owned = false)
        return cleanText(snippets.joinToString(" • "))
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

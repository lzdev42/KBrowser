package xyz.kbrowser.webview

import kotlinx.serialization.json.JsonPrimitive

enum class SnapshotMode { VIEWPORT, CLEAN }

data class SnapshotOptions(
    val compact: Boolean = true,
    val interactive: Boolean = false,
    val depth: Int? = null,
    val selector: String? = null,
    val urls: Boolean = false,
    val maxCharacters: Int? = null
) {
    init {
        require(depth == null || depth >= 0) { "depth must be nonnegative" }
        require(maxCharacters == null || maxCharacters > 0) { "maxCharacters must be positive" }
    }
}

/** The formatted snapshots and raw accessibility tree from one capture. */
data class SnapshotResult(
    /** YAML snapshot for human inspection. */
    val yaml: String,
    /** Unfiltered accessibility data for programmatic access. */
    val rawTree: AxTreeData,
    /** Compact plain-text snapshot for AI agents. Use its refs for browser actions. */
    val text: String
) {
    constructor(yaml: String, rawTree: AxTreeData) : this(yaml, rawTree, rawTree.toTextSnapshot())
}

private val controlRoles = setOf(
    "button", "link", "textbox", "checkbox", "radio", "combobox", "listbox", "menuitem",
    "menuitemcheckbox", "menuitemradio", "option", "searchbox", "slider", "spinbutton",
    "switch", "tab", "treeitem", "iframe"
)
private val contentRoles = setOf("heading", "listitem", "article", "region", "main", "navigation")
private val tableRoles = setOf("cell", "gridcell", "columnheader", "rowheader")
private val wrappers = setOf("generic", "none", "presentation", "")
private val rowRoles = setOf("row", "listitem", "article")
private val invisibleNameChars = setOf('\uFEFF', '\u200B', '\u2060')

private fun String.cleanName() = filterNot { it in invisibleNameChars }.replace('\u00A0', ' ')
private fun quote(text: String) = JsonPrimitive(text).toString()
private val bareToken = Regex("[a-zA-Z0-9_.:-]+")
private fun token(text: String) = if (bareToken.matches(text)) text else quote(text)
private fun AxNode.hasRef() = !refid.startsWith("ax_") && refid.isNotEmpty()
private fun AxNode.isControl() = role.lowercase() in controlRoles || state.containsKey("interaction")

private data class SnapshotNode(val node: AxNode, val children: List<SnapshotNode>, val context: String?)

fun AxTreeData.toYamlSnapshot(mode: SnapshotMode = SnapshotMode.VIEWPORT): String =
    toYamlSnapshot(mode, SnapshotOptions())

fun AxTreeData.toYamlSnapshot(mode: SnapshotMode, options: SnapshotOptions): String =
    projectSnapshot(mode, options, null)(false)

/** Emits a compact plain-text accessibility snapshot for AI agents. */
fun AxTreeData.toTextSnapshot(mode: SnapshotMode = SnapshotMode.VIEWPORT, options: SnapshotOptions = SnapshotOptions()): String =
    projectSnapshot(mode, options, null)(true)

internal fun AxTreeData.renderSnapshot(
    mode: SnapshotMode,
    options: SnapshotOptions,
    scope: Set<Long>?
): SnapshotResult {
    val render = projectSnapshot(mode, options, scope)
    return SnapshotResult(render(false), this, render(true))
}

private fun AxTreeData.projectSnapshot(
    mode: SnapshotMode,
    options: SnapshotOptions,
    scope: Set<Long>?
): (Boolean) -> String {
    if (nodes.isEmpty()) return { "" }
    require(options.selector == null || scope != null) { "Selector scoping requires a page snapshot" }

    val index = nodes.associateBy { it.refid }
    val children = nodes.flatMap { it.childIds }.toHashSet()
    val visited = mutableSetOf<String>()
    fun rowContext(node: AxNode): String? {
        val words = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        fun collect(current: AxNode) {
            if (words.size >= 4 || !seen.add(current.refid) || current.isControl() || current.role.equals("ListMarker", ignoreCase = true)) return
            val name = current.text.cleanName().trim()
            if (name.isNotEmpty()) words.add(name)
            else current.childIds.mapNotNull(index::get).forEach(::collect)
        }
        collect(node)
        return words.distinct().joinToString(" ").take(80).ifBlank { null }
    }

    fun project(node: AxNode, insideScope: Boolean, parentVisible: Boolean, context: String?): List<SnapshotNode> {
        if (!visited.add(node.refid)) return emptyList()
        val role = node.role.lowercase()
        if (role == "inlinetextbox" || role == "listmarker" || node.tagName.startsWith("::")) return emptyList()
        val inScope = insideScope || node.backendNodeId?.let { scope?.contains(it) } == true
        val visible = intersectsViewport(node)
        val row = if (role in rowRoles && inScope) rowContext(node) ?: context else context
        val projected = node.childIds.flatMap { id ->
            index[id]?.let { project(it, inScope, visible || (parentVisible && !node.isVisible), row) }.orEmpty()
        }
        val merged = mutableListOf<SnapshotNode>()
        for (child in projected) {
            val previous = merged.lastOrNull()
            if (previous?.node?.role == "StaticText" && child.node.role == "StaticText") {
                merged[merged.lastIndex] = previous.copy(node = previous.node.copy(text = previous.node.text + child.node.text))
            } else {
                merged.add(child)
            }
        }
        val name = node.text.cleanName()
        if (merged.size == 1 && merged[0].node.role == "StaticText" && merged[0].node.text == name) merged.clear()

        if (!inScope || node.ignored || role == "rootwebarea" || role == "webarea") return merged
        if (mode == SnapshotMode.VIEWPORT && !visible &&
            !(role == "statictext" && parentVisible && !node.isVisible)
        ) {
            // Keep semantic context around visible descendants, including large containers.
            if (merged.isEmpty() || node.isControl()) return merged
        }
        if (role == "statictext" && name.isBlank()) return merged
        val canAct = node.hasRef() && (node.isControl() || "scrollable" in node.state || role in tableRoles || (role in contentRoles && name.isNotBlank()))
        if (options.interactive && !canAct) return merged
        if (role in wrappers && !canAct && name.isBlank() && merged.size <= 1) return merged
        if (options.compact && !canAct && name.isBlank() && node.state.isEmpty() && merged.isEmpty()) return merged
        return listOf(SnapshotNode(node.copy(text = name, refid = if (canAct) node.refid else ""), merged, row))
    }

    val roots = nodes.filter { it.refid !in children }.flatMap { project(it, scope == null, false, null) }
    val labels = mutableMapOf<Pair<String, String>, Int>()
    fun count(items: List<SnapshotNode>, depth: Int) {
        if (options.depth?.let { depth > it } == true) return
        for (item in items) {
            if (item.node.isControl()) {
                val key = item.node.role to item.node.text
                labels[key] = (labels[key] ?: 0) + 1
            }
            count(item.children, depth + 1)
        }
    }
    count(roots, 0)

    fun fields(item: SnapshotNode): List<Pair<String, String>> = buildList {
        val node = item.node
        if (node.refid.isNotEmpty()) add("refid" to node.refid)
        for ((key, value) in node.state) add(key to value)
        if (node.isControl() && (node.text.isBlank() || (labels[node.role to node.text] ?: 0) > 1)) {
            val hint = listOfNotNull(node.hint, item.context?.let { "in: $it" }).joinToString("; ")
            if (hint.isNotBlank()) add("hint" to hint)
        }
        node.occludedBy?.let { add("occludedBy" to it) }
        if (options.urls) node.attributes["href"]?.let { add("href" to it) }
    }

    return { text ->
        val output = StringBuilder()
        output.append("url: ").append(quote(url)).append('\n')
        output.append("innerWidth: ").append(innerWidth).append('\n')
        output.append("innerHeight: ").append(innerHeight).append('\n')
        output.append("scrollX: ").append(scrollX).append('\n')
        output.append("scrollY: ").append(scrollY).append('\n')
        if (mode == SnapshotMode.CLEAN) {
            output.append("documentWidth: ").append(documentWidth).append('\n')
            output.append("documentHeight: ").append(documentHeight).append('\n')
        }
        var written = 0
        var truncated = false
        fun emit(items: List<SnapshotNode>, depth: Int, header: String) {
            if (options.depth?.let { depth > it } == true) return
            var first = true
            for (item in items) {
                val node = item.node
                val indent = "  ".repeat(if (text) depth else depth * 2 + 1)
                val role = node.role.ifEmpty { "generic" }
                val fields = fields(item)
                val line = buildString {
                    if (text) {
                        append(indent).append("- ").append(token(role))
                        if (node.text.isNotEmpty()) append(' ').append(quote(node.text))
                        for ((key, value) in fields) {
                            append(" [").append(if (key == "refid") "ref" else key)
                                .append('=').append(token(value)).append(']')
                        }
                        append('\n')
                    } else {
                        append(indent).append("- role: ").append(quote(role)).append('\n')
                        fields.firstOrNull { it.first == "refid" }?.let { (_, value) ->
                            append(indent).append("  refid: ").append(quote(value)).append('\n')
                        }
                        if (node.text.isNotEmpty()) append(indent).append("  text: ").append(quote(node.text)).append('\n')
                        for ((key, value) in fields) {
                            if (key != "refid") append(indent).append("  ").append(key).append(": ").append(quote(value)).append('\n')
                        }
                    }
                }
                val extra = line.length.toLong() + if (first) header.length else 0
                if (options.maxCharacters?.let { output.length + extra > it } == true) {
                    truncated = true
                    continue
                }
                if (first) output.append(header)
                first = false
                output.append(line)
                written++
                emit(item.children, depth + 1, if (text) "" else "$indent  children:\n")
            }
        }
        emit(roots, 0, "nodes:\n")
        if (written == 0) output.append("nodes: []\n")
        if (truncated) output.append("truncated: true\n")
        output.toString().trimEnd()
    }
}

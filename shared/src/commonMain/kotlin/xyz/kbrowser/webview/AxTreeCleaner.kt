package xyz.kbrowser.webview

internal fun AxTreeData.intersectsViewport(node: AxNode): Boolean =
    node.isVisible && node.width > 0 && node.height > 0 &&
        node.x < scrollX.toLong() + innerWidth && node.x.toLong() + node.width > scrollX &&
        node.y < scrollY.toLong() + innerHeight && node.y.toLong() + node.height > scrollY

/** Keeps nodes with a box intersecting the viewport for the debug overlay. */
fun AxTreeData.getCleanedAxTree(): AxTreeData {
    val visible = nodes.filter { !it.ignored && intersectsViewport(it) }
    return copy(nodes = visible, totalElements = visible.size, visibleElements = visible.size, hiddenElements = 0)
}

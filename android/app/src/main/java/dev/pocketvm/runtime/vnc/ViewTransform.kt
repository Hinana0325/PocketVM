package dev.pocketvm.runtime.vnc

/**
 * 内置 VNC 画面缩放/平移（阶段 2，纯逻辑，无 Android 依赖，可单测）。
 *
 * zoom = 1 且 pan = 0 就是等比适配（黑边）布局，与阶段 1 完全一致；
 * 放大后允许双指平移，但平移会被钳制在画面边界内（不允许把画面滑出容器留空边）。
 */
data class ViewTransform(
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 4f
    }
}

/**
 * 带缩放/平移的显示布局：等价于 [fitLayout] 的结果按 [ViewTransform.zoom] 放大，
 * 再按 pan 平移并钳制在边界内。容器/帧缓冲无效时返回全 0 布局。
 */
fun zoomedLayout(
    containerWidth: Float,
    containerHeight: Float,
    fbWidth: Int,
    fbHeight: Int,
    transform: ViewTransform,
): FitLayout {
    val base = fitLayout(containerWidth, containerHeight, fbWidth, fbHeight)
    if (base.scale <= 0f) return base
    val clamped = clampTransform(
        transform, containerWidth, containerHeight, fbWidth, fbHeight,
    )
    val scale = base.scale * clamped.zoom
    val drawnWidth = fbWidth * scale
    val drawnHeight = fbHeight * scale
    return FitLayout(
        scale = scale,
        offsetX = (containerWidth - drawnWidth) / 2f + clamped.panX,
        offsetY = (containerHeight - drawnHeight) / 2f + clamped.panY,
        drawnWidth = drawnWidth,
        drawnHeight = drawnHeight,
    )
}

/**
 * 把变换钳制到合法范围：zoom ∈ [MIN_ZOOM, MAX_ZOOM]；
 * 画面小于容器时 pan 归零（居中），大于容器时 pan 只能到画面边缘贴住容器边缘。
 */
fun clampTransform(
    transform: ViewTransform,
    containerWidth: Float,
    containerHeight: Float,
    fbWidth: Int,
    fbHeight: Int,
): ViewTransform {
    if (containerWidth <= 0f || containerHeight <= 0f || fbWidth <= 0 || fbHeight <= 0) {
        return ViewTransform()
    }
    val zoom = if (transform.zoom.isNaN()) 1f
    else transform.zoom.coerceIn(ViewTransform.MIN_ZOOM, ViewTransform.MAX_ZOOM)
    if (zoom <= ViewTransform.MIN_ZOOM) return ViewTransform()
    val base = fitLayout(containerWidth, containerHeight, fbWidth, fbHeight)
    val scale = base.scale * zoom
    val drawnWidth = fbWidth * scale
    val drawnHeight = fbHeight * scale
    val maxPanX = ((drawnWidth - containerWidth) / 2f).coerceAtLeast(0f)
    val maxPanY = ((drawnHeight - containerHeight) / 2f).coerceAtLeast(0f)
    val panX = if (transform.panX.isNaN()) 0f else transform.panX.coerceIn(-maxPanX, maxPanX)
    val panY = if (transform.panY.isNaN()) 0f else transform.panY.coerceIn(-maxPanY, maxPanY)
    return ViewTransform(zoom = zoom, panX = panX, panY = panY)
}

/**
 * 以容器坐标 (focusX, focusY) 为焦点缩放：焦点下面的客户机画面点保持不动。
 * 用于双指捏合（factor = 当前两指距离 / 上一拍两指距离）。
 */
fun zoomAround(
    transform: ViewTransform,
    factor: Float,
    focusX: Float,
    focusY: Float,
    containerWidth: Float,
    containerHeight: Float,
    fbWidth: Int,
    fbHeight: Int,
): ViewTransform {
    if (!factor.isFinite() || factor <= 0f) return clampTransform(
        transform, containerWidth, containerHeight, fbWidth, fbHeight,
    )
    val current = clampTransform(transform, containerWidth, containerHeight, fbWidth, fbHeight)
    val layout = zoomedLayout(containerWidth, containerHeight, fbWidth, fbHeight, current)
    if (layout.scale <= 0f) return current
    // 焦点处对应的客户机连续坐标（落在黑边上时钳到画面边缘）。
    val guestX = ((focusX - layout.offsetX) / layout.scale).coerceIn(0f, fbWidth.toFloat())
    val guestY = ((focusY - layout.offsetY) / layout.scale).coerceIn(0f, fbHeight.toFloat())
    val newZoom = (current.zoom * factor).coerceIn(ViewTransform.MIN_ZOOM, ViewTransform.MAX_ZOOM)
    val base = fitLayout(containerWidth, containerHeight, fbWidth, fbHeight)
    val newScale = base.scale * newZoom
    val drawnWidth = fbWidth * newScale
    val drawnHeight = fbHeight * newScale
    val desired = ViewTransform(
        zoom = newZoom,
        panX = focusX - guestX * newScale - (containerWidth - drawnWidth) / 2f,
        panY = focusY - guestY * newScale - (containerHeight - drawnHeight) / 2f,
    )
    return clampTransform(desired, containerWidth, containerHeight, fbWidth, fbHeight)
}

/** 平移画面（容器像素位移），结果按边界钳制；未放大时保持居中。 */
fun panBy(
    transform: ViewTransform,
    dx: Float,
    dy: Float,
    containerWidth: Float,
    containerHeight: Float,
    fbWidth: Int,
    fbHeight: Int,
): ViewTransform {
    val current = clampTransform(transform, containerWidth, containerHeight, fbWidth, fbHeight)
    if (current.zoom <= ViewTransform.MIN_ZOOM) return ViewTransform()
    return clampTransform(
        current.copy(panX = current.panX + dx, panY = current.panY + dy),
        containerWidth, containerHeight, fbWidth, fbHeight,
    )
}
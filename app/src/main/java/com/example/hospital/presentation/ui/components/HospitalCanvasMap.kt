package com.example.hospital.presentation.ui.components

import android.opengl.GLSurfaceView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Elevator
import androidx.compose.material.icons.filled.Stairs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.hospital.domain.model.Floor
import com.example.hospital.domain.model.HospitalRoute
import com.example.hospital.domain.model.Point2D
import com.example.hospital.domain.model.Room
import com.example.hospital.domain.model.isSpot
import com.example.hospital.presentation.util.AppLanguage
import com.example.hospital.presentation.util.HospitalLocalization
import com.example.ui.theme.MapAmber
import com.example.ui.theme.MapBluePrimary
import com.example.ui.theme.MapElevatorGreen
import com.example.ui.theme.MapInk
import com.example.ui.theme.MapInkMuted
import com.example.ui.theme.MapRedAlert
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen indoor map.
 *
 * - selectedFloorLevel == null → isometric stack of every floor ("Tất cả").
 *   Drag = orbit (spin/tilt), pinch = zoom, tap a floor = open it in 2D.
 * - selectedFloorLevel == N    → flat 2D plan of floor N, auto-rotated 90° on portrait
 *   screens so the wide plan (≈2.4:1) fills the phone. Drag = pan, pinch = zoom, tap room = details.
 *
 * Switching between the two animates one camera (tilt/spin/zoom/pan) + per-floor Z/alpha
 * over [MapCameraMath.TRANSITION_MS] ms, so the chosen floor flies out of the stack and flattens.
 * Room labels are drawn upright in screen space and only when they fit inside their room.
 */
@Composable
fun HospitalCanvasMap(
    floors: List<Floor>,
    selectedFloorLevel: Int?,
    currentRoute: HospitalRoute?,
    startRoom: Room?,
    destRoom: Room?,
    selectedRoom: Room?,
    language: AppLanguage,
    viewportInsets: MapViewportInsets,
    recenterRequest: Int,
    userPosition: Point2D? = null,
    userFloorLevel: Int? = null,
    userHeadingDegrees: Float? = null, // plan heading (0 = up, clockwise); null = dot without arrow
    isNavigating: Boolean = false,
    isFollowing: Boolean = false,   // directions camera on (see FOLLOW_*)
    routeCourse: Float? = null,     // plan direction the camera turns up while following
    onUserMovedMap: () -> Unit = {}, // a drag while following: stop following
    onRoomClick: (Room) -> Unit,
    onSelectFloor: (Int?) -> Unit,
    onEmptyTap: (Point2D?) -> Unit, // plan point tapped outside rooms (2D), null in 3D
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val elevatorPainter = rememberVectorPainter(Icons.Filled.Elevator)
    val stairsPainter = rememberVectorPainter(Icons.Filled.Stairs)

    // Outside has its own survey origin. Never include it in stack height, picking or pins.
    val outside = floors.any { it.isOutdoor && it.level == selectedFloorLevel }
    val sortedFloors = remember(floors, outside) {
        floors.filter { it.isOutdoor == outside }.sortedBy { it.level }
    }
    val dataFloor = sortedFloors.firstOrNull { !it.isTodo }
    val planW = dataFloor?.width ?: 1795f
    val planH = dataFloor?.height ?: 734f
    val shafts = remember(sortedFloors) { connectingShafts(sortedFloors) }
    val labelTexts = remember(sortedFloors, language) {
        sortedFloors.flatMap { it.rooms }.associate { it.id to HospitalLocalization.roomLabel(it, language) }
    }
    val routeLevels = remember(currentRoute) { currentRoute?.segments?.map { it.floorLevel }?.toSet() ?: emptySet() }

    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var camera by remember { mutableStateOf<MapCamera?>(null) }
    var floorVisuals by remember { mutableStateOf<Map<Int, FloorVisual>>(emptyMap()) }
    var isTransitioning by remember { mutableStateOf(false) }
    var fitScale by remember { mutableFloatStateOf(1f) }
    var isoTilt by remember { mutableFloatStateOf(MapCameraMath.ISO_TILT) }
    var isoSpin by remember { mutableFloatStateOf(MapCameraMath.ISO_SPIN) }
    val overlayAlpha = remember { Animatable(1f) }

    val latestInsets by rememberUpdatedState(viewportInsets)
    val latestOnRoomClick by rememberUpdatedState(onRoomClick)
    val latestOnSelectFloor by rememberUpdatedState(onSelectFloor)
    val latestOnEmptyTap by rememberUpdatedState(onEmptyTap)
    val latestOnUserMovedMap by rememberUpdatedState(onUserMovedMap)
    val latestUserPosition by rememberUpdatedState(userPosition)
    val latestUserFloor by rememberUpdatedState(userFloorLevel)
    val latestCourse by rememberUpdatedState(routeCourse)
    // follow zoom as a multiple of the floor fit; a pinch while following changes it (web: S.followZoom)
    var followZoom by remember { mutableFloatStateOf(FOLLOW_ZOOM) }
    val following = isNavigating && isFollowing && selectedFloorLevel != null
    val insetsReady = viewportInsets.top > 0f

    // Camera fit + 3D ↔ 2D transition
    // isNavigating: leaving directions fits the floor again (tilt back to 0), like the web's go(view)
    LaunchedEffect(selectedFloorLevel, recenterRequest, viewSize, sortedFloors, insetsReady, isNavigating) {
        if (viewSize.width == 0 || viewSize.height == 0 || sortedFloors.isEmpty()) return@LaunchedEffect
        val w = viewSize.width.toFloat()
        val h = viewSize.height.toFloat()
        val selIdx = selectedFloorLevel?.let { l -> sortedFloors.indexOfFirst { it.level == l } }?.takeIf { it >= 0 }
        val targetVis = sortedFloors.mapIndexed { i, f ->
            f.level to FloorVisual(
                z = MapCameraMath.floorZ(i, sortedFloors.size, selIdx),
                alpha = if (selIdx == null || selIdx == i) 1f else 0f
            )
        }.toMap()
        val targetCam = if (selIdx == null) {
            MapCameraMath.fit(planW, planH, targetVis.values.map { it.z }, isoTilt, isoSpin, w, h, latestInsets, fillWidth2D = false)
        } else {
            val detailed = sortedFloors[selIdx].twin?.has("relief") == true
            val spin = if (detailed) { if (h > w) -70f else -10f } else if (h > w) 90f else 0f
            MapCameraMath.fit(planW, planH, listOf(0f), if (detailed) 34f else 0f, spin, w, h, latestInsets, fillWidth2D = true)
        }
        fitScale = targetCam.scale
        val fromCam = camera
        val fromVis = floorVisuals
        if (fromCam == null) {
            camera = targetCam
            floorVisuals = targetVis
            return@LaunchedEffect
        }
        isTransitioning = true
        try {
            val progress = Animatable(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(MapCameraMath.TRANSITION_MS, easing = CubicBezierEasing(0.6f, 0f, 0.2f, 1f))
            ) {
                val k = value
                camera = MapCameraMath.lerp(fromCam, targetCam, k)
                floorVisuals = targetVis.mapValues { (level, to) ->
                    val from = fromVis[level] ?: to
                    val appearing = to.alpha > from.alpha
                    // appearing floors fade in slightly later, leaving floors fade out early
                    val ak = if (appearing) ((k - 0.2f) / 0.55f).coerceIn(0f, 1f) else (k / 0.55f).coerceIn(0f, 1f)
                    FloorVisual(from.z + (to.z - from.z) * k, from.alpha + (to.alpha - from.alpha) * ak)
                }
            }
        } finally {
            isTransitioning = false
        }
    }

    // Labels / pins / floor tags fade back in after each transition
    LaunchedEffect(isTransitioning) {
        if (isTransitioning) overlayAlpha.snapTo(0f) else overlayAlpha.animateTo(1f, tween(240))
    }

    val infiniteTransition = rememberInfiniteTransition(label = "user_pulse")
    val pulseProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1300, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse_progress"
    )

    LaunchedEffect(isNavigating) { if (isNavigating) followZoom = FOLLOW_ZOOM }

    // Directions camera (web followStep): each frame the camera eases toward zoomed in, tilted, spun so the
    // route piece under the dot points up (by the route, not the compass: indoors the compass shakes the map),
    // and the dot low on the screen so more of the way ahead shows. Nothing jumps.
    LaunchedEffect(following, selectedFloorLevel) {
        if (!following) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameMillis { now ->
                val dt = if (last == 0L) 0L else min(100L, now - last)
                last = now
                val c = camera
                val pos = latestUserPosition
                val course = latestCourse
                if (c == null || pos == null || course == null || isTransitioning || latestUserFloor != selectedFloorLevel) return@withFrameMillis
                val w = viewSize.width.toFloat()
                val h = viewSize.height.toFloat()
                if (w <= 0f || h <= 0f) return@withFrameMillis
                val ins = latestInsets
                val k = 1f - exp(-dt / FOLLOW_MS)
                val targetScale = fitScale * followZoom
                val anchor = Offset(ins.start + (w - ins.start - ins.end) / 2f, ins.top + (h - ins.top - ins.bottom) * FOLLOW_DOT_Y)
                val from = MapProjector(c, planW, planH, w, h).project(pos.x, pos.y, 0f)
                val s = c.scale + (targetScale - c.scale) * k
                val tilt = c.tiltDeg + (FOLLOW_TILT - c.tiltDeg) * k
                val spin = c.spinDeg + wrapDeg(-course - c.spinDeg) * k
                val to = Offset(from.x + (anchor.x - from.x) * k, from.y + (anchor.y - from.y) * k)
                // where the dot lands with this tilt/spin at scale 1, no pan, relative to the view centre
                val v = MapProjector(MapCamera(tilt, spin, 1f, 0f, 0f), planW, planH, w, h).project(pos.x, pos.y, 0f)
                val vx = v.x - w / 2f
                val vy = v.y - h / 2f
                val next = MapCamera(tilt, spin, s, to.x - w / 2f - s * vx, to.y - h / 2f - s * vy)
                val still = kotlin.math.abs(next.scale - c.scale) < c.scale * 1e-4f && kotlin.math.abs(next.tiltDeg - c.tiltDeg) < 0.02f &&
                    kotlin.math.abs(wrapDeg(next.spinDeg - c.spinDeg)) < 0.02f && kotlin.math.abs(next.tx - c.tx) < 0.2f && kotlin.math.abs(next.ty - c.ty) < 0.2f
                if (!still) camera = next
            }
        }
    }

    val is3dView = selectedFloorLevel == null

    // OpenGL view: meshes built once per data load / route change, then only the camera moves
    val renderer = remember { MapGlRenderer() }
    var glView by remember { mutableStateOf<GLSurfaceView?>(null) }
    val floorMeshes = remember(sortedFloors, planW, planH) { sortedFloors.associate { it.level to MapGlMesh.floorMesh(it, planW, planH) } }
    val routeMeshes = remember(currentRoute) { MapGlMesh.routeMeshes(currentRoute) }
    val roomIndex = remember(sortedFloors) { sortedFloors.flatMap { f -> f.rooms.mapIndexed { i, r -> r.id to i } }.toMap() }
    SideEffect {
        renderer.floorMeshes = floorMeshes
        renderer.routeMeshes = routeMeshes
        glView?.let {
            // chevrons and beams move: every frame while a route is shown, otherwise only on change
            it.renderMode = if (routeMeshes.isEmpty()) GLSurfaceView.RENDERMODE_WHEN_DIRTY else GLSurfaceView.RENDERMODE_CONTINUOUSLY
            it.requestRender()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, glView) {
        val v = glView
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) v?.onResume() else if (e == Lifecycle.Event.ON_PAUSE) v?.onPause()
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { viewSize = it }
            .pointerInput(is3dView, following) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val c = camera ?: return@detectTransformGestures
                    if (isTransitioning) return@detectTransformGestures
                    if (following) {
                        // following: a pinch only changes the zoom, a drag lets go of the dot (web pointermove)
                        if (zoom != 1f) {
                            followZoom = (c.scale * zoom / fitScale).coerceIn(0.6f, 7f)
                            return@detectTransformGestures
                        }
                        latestOnUserMovedMap()
                    }
                    var next = MapCameraMath.zoomAbout(
                        c, zoom, centroid, size.width.toFloat(), size.height.toFloat(),
                        minScale = fitScale * 0.6f, maxScale = fitScale * 7f
                    )
                    next = if (is3dView) {
                        val spin = next.spinDeg + pan.x / density * 0.35f
                        val tilt = (next.tiltDeg - pan.y / density * 0.3f).coerceIn(MapCameraMath.MIN_TILT, MapCameraMath.MAX_TILT)
                        isoSpin = spin
                        isoTilt = tilt
                        next.copy(spinDeg = spin, tiltDeg = tilt)
                    } else {
                        next.copy(tx = next.tx + pan.x, ty = next.ty + pan.y)
                    }
                    camera = next
                }
            }
            .pointerInput(selectedFloorLevel, sortedFloors) {
                detectTapGestures { p ->
                    val c = camera ?: return@detectTapGestures
                    if (isTransitioning) return@detectTapGestures
                    val pj = MapProjector(c, planW, planH, size.width.toFloat(), size.height.toFloat())
                    if (selectedFloorLevel == null) {
                        val hit = sortedFloors.asReversed().firstOrNull { f ->
                            val v = floorVisuals[f.level] ?: return@firstOrNull false
                            pointInPolygon(p, plateCorners(planW, planH).map { pj.project(it.x, it.y, v.z) })
                        }
                        if (hit != null) latestOnSelectFloor(hit.level) else latestOnEmptyTap(null)
                    } else {
                        val floor = sortedFloors.firstOrNull { it.level == selectedFloorLevel }
                        val world = pj.unproject(p.x, p.y)
                        val top = if (floor?.twin?.has("relief") == true) world else pj.unproject(p.x, p.y, MapGlMesh.ROOM_H)
                        val room = if (floor != null && !floor.isTodo && top != null) {
                            floor.rooms.lastOrNull { it.polygon.size >= 3 && pointInPolygon(top.x, top.y, it.polygon) }
                        } else null
                        if (room != null) latestOnRoomClick(room) else latestOnEmptyTap(world?.let { Point2D(it.x, it.y) })
                    }
                }
            }
            .testTag("hospital_map_canvas")
    ) {
        // Floors, rooms and the route: OpenGL (MapGl.kt). Everything below is the overlay drawn on top.
        AndroidView(
            factory = { ctx ->
                GLSurfaceView(ctx).apply {
                    setEGLContextClientVersion(2)
                    setEGLConfigChooser(msaaConfigChooser)
                    preserveEGLContextOnPause = true
                    setRenderer(renderer)
                    renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    glView = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )
        // Overlay: redrawn only when the camera or the data changes (the pulsing dot has its own layer below)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cam = camera ?: return@Canvas
            fun hl(r: Room?, f: Floor) = if (r != null && r.floorLevel == f.level) roomIndex[r.id] ?: -9 else -9
            val frame = MapGlRenderer.Frame(
                cam, size.width, size.height, planW, planH, density, raise = 1.6f, xray = !is3dView,
                floors = sortedFloors.map { f ->
                    val v = floorVisuals[f.level]
                    MapGlRenderer.FloorView(
                        f.level, v?.z ?: 0f, v?.alpha ?: 0f, is3dView && f.level in routeLevels,
                        hl(selectedRoom, f), hl(destRoom, f), hl(startRoom, f)
                    )
                }
            )
            if (frame != renderer.frame) {
                renderer.frame = frame
                glView?.requestRender()
            }
            val pj = MapProjector(cam, planW, planH, size.width, size.height)
            val oa = overlayAlpha.value

            if (is3dView && oa > 0f) {
                sortedFloors.filter { it.isTodo }.forEach { f ->
                    floorVisuals[f.level]?.takeIf { it.alpha > 0.01f }?.let { drawTodoText(f, it, pj, planW, planH, textMeasurer, language, oa) }
                }
            }

            if (oa > 0f) {
                if (is3dView) {
                    drawShaftLinks(shafts, floorVisuals, pj, oa)
                    drawTransferLink(currentRoute, floorVisuals, pj, oa)
                }
                drawRoutePins(currentRoute, floorVisuals, pj, oa, elevatorPainter, stairsPainter)
                selectedRoom?.takeIf { it.isSpot }?.let { spot -> // tapped corridor spot (web: blue pin)
                    val p = spot.labelAt
                    val v = floorVisuals[spot.floorLevel]
                    if (p != null && v != null && v.alpha > 0.5f) {
                        val o = pj.project(p.x, p.y, v.z)
                        drawCircle(Color.White, 9.dp.toPx(), o, alpha = oa)
                        drawCircle(MapBluePrimary, 6.dp.toPx(), o, alpha = oa)
                    }
                }
                if (is3dView) {
                    drawFloorTags(sortedFloors, floorVisuals, routeLevels, pj, planW, planH, textMeasurer, language, oa)
                } else {
                    val floor = sortedFloors.firstOrNull { it.level == selectedFloorLevel }
                    if (floor != null && !floor.isTodo) {
                        drawRoomLabels(floor, labelTexts, pj, fitScale, textMeasurer, language, oa)
                    }
                }
            }
        }
        // The pulsing dot redraws every frame; on its own layer so labels are not redrawn with it
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cam = camera ?: return@Canvas
            val oa = overlayAlpha.value
            if (oa > 0f && userPosition != null && userFloorLevel != null) {
                drawUserLocationWithHeading(
                    position = userPosition,
                    floorLevel = userFloorLevel,
                    headingDegrees = userHeadingDegrees,
                    floorVisuals = floorVisuals,
                    pj = MapProjector(cam, planW, planH, size.width, size.height),
                    alpha = oa,
                    pulseProgress = pulseProgress
                )
            }
        }
    }
}

// Directions camera, same numbers as the web (FOLLOW in app.js)
private const val FOLLOW_TILT = 33f    // degrees, enough to see the room blocks in 3D
private const val FOLLOW_ZOOM = 2.7f   // x floor fit
private const val FOLLOW_DOT_Y = 0.7f  // dot height in the free area (0 top, 1 bottom)
private const val FOLLOW_MS = 300f     // smoothing time

/** Signed angle in (-180, 180]. */
private fun wrapDeg(d: Float): Float {
    var r = d % 360f
    if (r > 180f) r -= 360f
    if (r <= -180f) r += 360f
    return r
}

// -----------------------------------------------------------------------------
// Floors
// -----------------------------------------------------------------------------

private fun plateCorners(planW: Float, planH: Float): List<Point2D> {
    val p = MapCameraMath.SLAB_PAD
    return listOf(Point2D(-p, -p), Point2D(planW + p, -p), Point2D(planW + p, planH + p), Point2D(-p, planH + p))
}

/** "Floor N — no map yet" over a floor that has no data (the plate itself is drawn by GL). */
private fun DrawScope.drawTodoText(
    floor: Floor,
    vis: FloorVisual,
    pj: MapProjector,
    planW: Float,
    planH: Float,
    textMeasurer: TextMeasurer,
    language: AppLanguage,
    textAlpha: Float
) {
    val c = pj.project(planW / 2f, planH / 2f, vis.z)
    val text = "${HospitalLocalization.getFloorLabel(floor.level, language)} — " +
        HospitalLocalization.t(language, "chưa có sơ đồ", "no map yet")
    val layout = textMeasurer.measure(text, TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MapInkMuted))
    drawText(layout, topLeft = Offset(c.x - layout.size.width / 2f, c.y - layout.size.height / 2f), alpha = vis.alpha * textAlpha)
}

// -----------------------------------------------------------------------------
// 3D-only overlays
// -----------------------------------------------------------------------------

private class ShaftLink(val lowLevel: Int, val highLevel: Int, val low: Room, val high: Room)

private fun connectingShafts(sorted: List<Floor>): List<ShaftLink> {
    val out = mutableListOf<ShaftLink>()
    for (i in 0 until sorted.size - 1) {
        val lo = sorted[i]; val hi = sorted[i + 1]
        if (lo.isTodo || hi.isTodo) continue
        val a = lo.rooms.filter { it.link != null }.associateBy { it.link!! }
        val b = hi.rooms.filter { it.link != null }.associateBy { it.link!! }
        a.keys.intersect(b.keys).forEach { k -> out += ShaftLink(lo.level, hi.level, a.getValue(k), b.getValue(k)) }
    }
    return out
}

private fun roomCenter(room: Room): Point2D = room.labelAt ?: Point2D(
    room.polygon.map { it.x }.average().toFloat(),
    room.polygon.map { it.y }.average().toFloat()
)

private fun DrawScope.drawShaftLinks(links: List<ShaftLink>, vis: Map<Int, FloorVisual>, pj: MapProjector, alpha: Float) {
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
    for (l in links) {
        val vl = vis[l.lowLevel] ?: continue
        val vh = vis[l.highLevel] ?: continue
        val cl = roomCenter(l.low); val ch = roomCenter(l.high)
        drawLine(
            color = if (l.low.kind == "elevator") MapElevatorGreen else MapAmber,
            start = pj.project(cl.x, cl.y, vl.z), end = pj.project(ch.x, ch.y, vh.z),
            strokeWidth = 1.5.dp.toPx(), pathEffect = dash, alpha = 0.7f * alpha * min(vl.alpha, vh.alpha)
        )
    }
}

private fun DrawScope.drawTransferLink(route: HospitalRoute?, vis: Map<Int, FloorVisual>, pj: MapProjector, alpha: Float) {
    val t = route?.transfer ?: return
    val va = vis[t.roomA.floorLevel] ?: return
    val vb = vis[t.roomB.floorLevel] ?: return
    val ca = roomCenter(t.roomA); val cb = roomCenter(t.roomB)
    val a = pj.project(ca.x, ca.y, va.z); val b = pj.project(cb.x, cb.y, vb.z)
    drawLine(Color.White, a, b, strokeWidth = 7.dp.toPx(), cap = StrokeCap.Round, alpha = alpha)
    drawLine(MapBluePrimary, a, b, strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round, alpha = alpha)
}

private fun DrawScope.drawFloorTags(
    floors: List<Floor>,
    vis: Map<Int, FloorVisual>,
    routeLevels: Set<Int>,
    pj: MapProjector,
    planW: Float,
    planH: Float,
    tm: TextMeasurer,
    language: AppLanguage,
    alpha: Float
) {
    for (f in floors) {
        val v = vis[f.level] ?: continue
        if (v.alpha < 0.5f) continue
        val left = plateCorners(planW, planH).map { pj.project(it.x, it.y, v.z) }.minByOrNull { it.x } ?: continue
        val onRoute = f.level in routeLevels
        val label = if (f.isTodo) HospitalLocalization.t(language, "Chưa có sơ đồ", "No map yet")
        else HospitalLocalization.t(language, "${f.rooms.size} phòng", "${f.rooms.size} rooms")
        val textLayout = tm.measure(label, TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (f.isTodo) MapInkMuted else MapInk))
        val numLayout = tm.measure("${f.level}", TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (onRoute) Color.White else MapInk))
        val h = 28.dp.toPx(); val badge = 20.dp.toPx(); val padL = 4.dp.toPx(); val gap = 6.dp.toPx(); val padR = 10.dp.toPx()
        val w = padL + badge + gap + textLayout.size.width + padR
        val x = max(8.dp.toPx(), left.x - 4.dp.toPx())
        val y = left.y - 10.dp.toPx() - h
        drawRoundRect(Color.Black.copy(alpha = 0.12f), Offset(x, y + 1.dp.toPx()), Size(w, h), androidx.compose.ui.geometry.CornerRadius(h / 2f), alpha = alpha)
        drawRoundRect(Color.White, Offset(x, y), Size(w, h), androidx.compose.ui.geometry.CornerRadius(h / 2f), alpha = alpha)
        if (onRoute) drawRoundRect(MapBluePrimary, Offset(x, y), Size(w, h), androidx.compose.ui.geometry.CornerRadius(h / 2f), style = Stroke(1.5.dp.toPx()), alpha = alpha)
        val bc = Offset(x + padL + badge / 2f, y + h / 2f)
        drawCircle(if (onRoute) MapBluePrimary else Color(0xFFE8EAED), badge / 2f, bc, alpha = alpha)
        drawText(numLayout, topLeft = Offset(bc.x - numLayout.size.width / 2f, bc.y - numLayout.size.height / 2f), alpha = alpha)
        drawText(textLayout, topLeft = Offset(x + padL + badge + gap, y + (h - textLayout.size.height) / 2f), alpha = alpha)
    }
}

// -----------------------------------------------------------------------------
// Pins (both views)
// -----------------------------------------------------------------------------

private fun DrawScope.drawRoutePins(
    route: HospitalRoute?,
    vis: Map<Int, FloorVisual>,
    pj: MapProjector,
    alpha: Float,
    elevatorPainter: VectorPainter,
    stairsPainter: VectorPainter
) {
    val r = route ?: return
    if (r.segments.isEmpty()) return
    val last = r.segments.last()
    fun visible(level: Int) = (vis[level]?.alpha ?: 0f) > 0.5f
    fun z(level: Int) = vis[level]?.z ?: 0f

    r.transfer?.let { t ->
        val painter = if (t.kind == "elevator") elevatorPainter else stairsPainter
        listOf(t.roomA, t.roomB).forEach { room ->
            if (!visible(room.floorLevel)) return@forEach
            val c = roomCenter(room)
            val o = pj.project(c.x, c.y, z(room.floorLevel))
            drawCircle(Color.White, 13.dp.toPx(), o, alpha = alpha)
            drawCircle(MapBluePrimary, 13.dp.toPx(), o, style = Stroke(2.dp.toPx()), alpha = alpha)
            val s = 16.dp.toPx()
            translate(o.x - s / 2f, o.y - s / 2f) {
                with(painter) { draw(Size(s, s), alpha = alpha, colorFilter = ColorFilter.tint(MapBluePrimary)) }
            }
        }
    }
    // No separate start pin: the user's dot sits on the route start (one marker, like the web).
    if (visible(last.floorLevel) && last.points.isNotEmpty()) {
        val p = last.points.last()
        val o = pj.project(p.x, p.y, z(last.floorLevel))
        val rr = 10.dp.toPx()
        val head = Offset(o.x, o.y - 22.dp.toPx())
        val tail = Path().apply {
            moveTo(head.x - rr * 0.8f, head.y + rr * 0.55f)
            lineTo(o.x, o.y)
            lineTo(head.x + rr * 0.8f, head.y + rr * 0.55f)
            close()
        }
        drawPath(tail, MapRedAlert, alpha = alpha)
        drawCircle(MapRedAlert, rr, head, alpha = alpha)
        drawCircle(Color.White, rr * 0.38f, head, alpha = alpha)
    }
}

private fun DrawScope.drawUserLocationWithHeading(
    position: Point2D,
    floorLevel: Int,
    headingDegrees: Float?,
    floorVisuals: Map<Int, FloorVisual>,
    pj: MapProjector,
    alpha: Float,
    pulseProgress: Float
) {
    val vis = floorVisuals[floorLevel] ?: return
    if (vis.alpha < 0.2f) return

    val z = vis.z
    val centerScreen = pj.project(position.x, position.y, z)

    val combinedAlpha = alpha * vis.alpha

    // Facing direction (plan heading: 0° = up (-Y), 90° = right (+X)) on screen; no cone/chevron when unknown
    val screenAngleRad: Float? = headingDegrees?.let { h ->
        val rad = Math.toRadians(h.toDouble())
        val forward = pj.project(position.x + (30f * kotlin.math.sin(rad)).toFloat(), position.y - (30f * kotlin.math.cos(rad)).toFloat(), z)
        kotlin.math.atan2(forward.y - centerScreen.y, forward.x - centerScreen.x)
    }

    if (screenAngleRad != null) {
        // 1. Directional Flashlight Beam / Heading Cone (Cơ chế xoay chỉ hướng theo cảm biến điện thoại)
        val beamRadius = 48.dp.toPx()
        val coneHalfAngle = Math.toRadians(32.0).toFloat()
        val leftAngle = screenAngleRad - coneHalfAngle
        val rightAngle = screenAngleRad + coneHalfAngle

        val beamPath = Path().apply {
            moveTo(centerScreen.x, centerScreen.y)
            val steps = 8
            for (i in 0..steps) {
                val a = leftAngle + (rightAngle - leftAngle) * (i.toFloat() / steps)
                val bx = centerScreen.x + beamRadius * kotlin.math.cos(a)
                val by = centerScreen.y + beamRadius * kotlin.math.sin(a)
                lineTo(bx, by)
            }
            close()
        }

        // Cone radial gradient: vivid soft blue at origin, fading to transparent at outer perimeter
        drawPath(
            path = beamPath,
            brush = Brush.radialGradient(
                colors = listOf(
                    MapBluePrimary.copy(alpha = 0.58f * combinedAlpha),
                    MapBluePrimary.copy(alpha = 0.20f * combinedAlpha),
                    Color.Transparent
                ),
                center = centerScreen,
                radius = beamRadius
            )
        )

        // Heading central beam pointer
        val tipX = centerScreen.x + (beamRadius * 0.72f) * kotlin.math.cos(screenAngleRad)
        val tipY = centerScreen.y + (beamRadius * 0.72f) * kotlin.math.sin(screenAngleRad)
        drawLine(
            color = MapBluePrimary.copy(alpha = 0.85f * combinedAlpha),
            start = centerScreen,
            end = Offset(tipX, tipY),
            strokeWidth = 2.5.dp.toPx(),
            cap = StrokeCap.Round
        )
    }

    // 2. Animated Radar Pulse Wave
    val maxPulseRadius = 26.dp.toPx()
    val pulseR = 8.dp.toPx() + (maxPulseRadius - 8.dp.toPx()) * pulseProgress
    val pulseA = (1f - pulseProgress).coerceIn(0f, 1f) * 0.45f * combinedAlpha
    drawCircle(
        color = MapBluePrimary.copy(alpha = pulseA),
        radius = pulseR,
        center = centerScreen
    )

    // 3. User Location Dot with high-contrast halo
    drawCircle(
        color = Color.Black.copy(alpha = 0.22f * combinedAlpha),
        radius = 12.dp.toPx(),
        center = centerScreen + Offset(0f, 1.5.dp.toPx())
    )
    drawCircle(
        color = Color.White,
        radius = 10.5.dp.toPx(),
        center = centerScreen,
        alpha = combinedAlpha
    )
    drawCircle(
        color = MapBluePrimary,
        radius = 7.5.dp.toPx(),
        center = centerScreen,
        alpha = combinedAlpha
    )

    // 4. Directional Navigation Chevron / Pointer right on the location dot
    if (screenAngleRad == null) return
    val arrowLen = 6.dp.toPx()
    val arrowWidth = 4.5.dp.toPx()
    val arrowTipX = centerScreen.x + arrowLen * kotlin.math.cos(screenAngleRad)
    val arrowTipY = centerScreen.y + arrowLen * kotlin.math.sin(screenAngleRad)
    val leftRad = screenAngleRad + Math.toRadians(140.0).toFloat()
    val rightRad = screenAngleRad - Math.toRadians(140.0).toFloat()
    val leftX = centerScreen.x + arrowWidth * kotlin.math.cos(leftRad)
    val leftY = centerScreen.y + arrowWidth * kotlin.math.sin(leftRad)
    val rightX = centerScreen.x + arrowWidth * kotlin.math.cos(rightRad)
    val rightY = centerScreen.y + arrowWidth * kotlin.math.sin(rightRad)

    val chevronPath = Path().apply {
        moveTo(arrowTipX, arrowTipY)
        lineTo(leftX, leftY)
        lineTo(
            centerScreen.x - (arrowLen * 0.25f) * kotlin.math.cos(screenAngleRad),
            centerScreen.y - (arrowLen * 0.25f) * kotlin.math.sin(screenAngleRad)
        )
        lineTo(rightX, rightY)
        close()
    }
    drawPath(chevronPath, Color.White, alpha = combinedAlpha)
}

// -----------------------------------------------------------------------------
// 2D labels — upright, sized by zoom, hidden when they don't fit their room
// -----------------------------------------------------------------------------

private fun DrawScope.drawRoomLabels(
    floor: Floor,
    labelTexts: Map<String, String>,
    pj: MapProjector,
    fitScale: Float,
    tm: TextMeasurer,
    language: AppLanguage,
    alpha: Float
) {
    val ratio = pj.cam.scale / fitScale
    if (floor.twin?.has("relief") == true) {
        val drawn = mutableListOf<androidx.compose.ui.geometry.Rect>()
        val priority = listOf("g-bo", "bo", "g-tiep", "g-day18", "g-troi", "g-thuoc", "g-a",
            "g-cho-b", "g-cot", "g-nhi", "g-day", "g-kinh", "g-quay", "cd", "cho", "sanh-b", "cap",
            "vao", "kinh", "truc", "cho-kinh", "goc", "bl", "san-cay", "duong", "mai", "ngo", "bon")
        for (room in floor.rooms.sortedBy { priority.indexOf(it.code).let { i -> if (i < 0) 100 else i } }) {
            if (room.code !in priority && ratio < 2.4f) continue
            val title = labelTexts[room.id]?.substringBefore(",") ?: continue
            val stair = room.kind == "stair"
            val layout = tm.measure(title, TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold,
                color = if (stair) Color.White else MapInk), maxLines = 1, overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = 140.dp.toPx().toInt()))
            val pt = roomCenter(room)
            val base = pj.project(pt.x, pt.y, 0f)
            val bw = layout.size.width + 16.dp.toPx()
            val bh = layout.size.height + 10.dp.toPx()
            val bounds = androidx.compose.ui.geometry.Rect(base.x - bw/2, base.y - bh - 20.dp.toPx(),
                base.x + bw/2, base.y - 20.dp.toPx())
            if (bounds.left < 0 || bounds.right > size.width || bounds.top < 0 || bounds.bottom > size.height ||
                drawn.any { it.overlaps(bounds) }) continue
            drawn.add(bounds.inflate(5.dp.toPx()))
            drawLine(MapInk, Offset(base.x, bounds.bottom), base, 1.dp.toPx(), alpha = alpha)
            drawCircle(MapInk, 3.dp.toPx(), base, alpha = alpha)
            drawRoundRect(if (stair) Color(0xFFA3520C) else Color.White, bounds.topLeft,
                Size(bw,bh), androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()), alpha = alpha)
            drawText(layout, topLeft = bounds.topLeft + Offset(8.dp.toPx(),5.dp.toPx()), alpha = alpha)
        }
        return
    }
    val fs = (9f + (ratio - 1f) * 2.2f).coerceIn(9f, 13f)
    for (room in floor.rooms) {
        if (room.name.isBlank() || room.polygon.size < 3) continue
        val text = labelTexts[room.id] ?: continue
        // room labels sit on top of the GL room blocks
        val box = projectedBox(room.boundsLeft, room.boundsTop, room.boundsLeft + room.boundsWidth, room.boundsTop + room.boundsHeight, pj, MapGlMesh.ROOM_H)
        val c = room.labelAt?.let { pj.project(it.x, it.y, MapGlMesh.ROOM_H) } ?: Offset((box[0] + box[2]) / 2f, (box[1] + box[3]) / 2f)
        val bw = if (room.labelAt != null) 2f * min(c.x - box[0], box[2] - c.x) else box[2] - box[0]
        val bh = if (room.labelAt != null) 2f * min(c.y - box[1], box[3] - c.y) else box[3] - box[1]
        val style = TextStyle(
            fontSize = fs.sp, lineHeight = (fs * 1.15f).sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center, color = cachedColor(room.textColorHex, MapInk)
        )
        drawFittedLabel(tm, text, c, bw, bh, style, alpha)
    }
    for (label in floor.labels) {
        val box = projectedBox(label.x - label.w / 2f, label.y - label.h / 2f, label.x + label.w / 2f, label.y + label.h / 2f, pj)
        val c = pj.project(label.x, label.y, 0f)
        val text = HospitalLocalization.sentenceCase(
            if (language == AppLanguage.ENGLISH && label.nameEn.isNotBlank()) label.nameEn else label.name
        ).uppercase()
        val style = TextStyle(
            fontSize = (fs - 1f).sp, lineHeight = (fs * 1.1f).sp, fontWeight = FontWeight.Bold, letterSpacing = 0.4.sp,
            textAlign = TextAlign.Center, color = Color(0xFF3C4043),
            shadow = Shadow(Color.White, Offset.Zero, blurRadius = 6f)
        )
        drawFittedLabel(tm, text, c, box[2] - box[0], box[3] - box[1], style, alpha)
    }
}

private fun projectedBox(x0: Float, y0: Float, x1: Float, y1: Float, pj: MapProjector, z: Float = 0f): FloatArray {
    val pts = listOf(pj.project(x0, y0, z), pj.project(x1, y0, z), pj.project(x1, y1, z), pj.project(x0, y1, z))
    return floatArrayOf(pts.minOf { it.x }, pts.minOf { it.y }, pts.maxOf { it.x }, pts.maxOf { it.y })
}

private fun DrawScope.drawFittedLabel(
    tm: TextMeasurer,
    text: String,
    center: Offset,
    boxW: Float,
    boxH: Float,
    style: TextStyle,
    alpha: Float
) {
    val margin = 40.dp.toPx()
    if (center.x < -margin || center.y < -margin || center.x > size.width + margin || center.y > size.height + margin) return
    if (boxW < 24.dp.toPx() || boxH < 12.dp.toPx()) return
    // quantize width so the TextMeasurer cache is hit while panning/zooming
    val step = 8
    val maxW = ((boxW - 4.dp.toPx()).toInt() / step) * step
    if (maxW <= 0) return
    val layout = tm.measure(
        text = text, style = style, overflow = TextOverflow.Clip, softWrap = true, maxLines = 3,
        constraints = Constraints(maxWidth = maxW)
    )
    if (layout.hasVisualOverflow || layout.size.height > boxH - 2f) return
    // never break inside a word — hide the label instead
    for (i in 0 until layout.lineCount - 1) {
        val end = layout.getLineEnd(i)
        if (end in 1 until text.length && text[end - 1] != ' ' && text[end] != ' ') return
    }
    drawText(layout, topLeft = Offset(center.x - layout.size.width / 2f, center.y - layout.size.height / 2f), alpha = alpha)
}

// -----------------------------------------------------------------------------
// Helpers
// -----------------------------------------------------------------------------

private val colorCache = HashMap<String, Color>()

private fun cachedColor(hex: String, fallback: Color): Color =
    colorCache.getOrPut(hex) {
        try { Color(android.graphics.Color.parseColor(hex)) } catch (_: Exception) { fallback }
    }

private fun pointInPolygon(x: Float, y: Float, poly: List<Point2D>): Boolean {
    var inside = false
    var j = poly.size - 1
    for (i in poly.indices) {
        val pi = poly[i]; val pj = poly[j]
        if ((pi.y > y) != (pj.y > y) && x < (pj.x - pi.x) * (y - pi.y) / (pj.y - pi.y) + pi.x) inside = !inside
        j = i
    }
    return inside
}

private fun pointInPolygon(p: Offset, poly: List<Offset>): Boolean {
    var inside = false
    var j = poly.size - 1
    for (i in poly.indices) {
        val a = poly[i]; val b = poly[j]
        if ((a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) inside = !inside
        j = i
    }
    return inside
}

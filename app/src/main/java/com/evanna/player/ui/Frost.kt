package com.evanna.player.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Trace
import android.view.PixelCopy
import android.view.View
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isFinite
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.evanna.player.boxBlur
import com.evanna.player.ui.glass.GlassTier
import com.evanna.player.ui.glass.LocalGlass
import com.evanna.player.ui.glass.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * A blurred still of the app window, taken once when a menu or sheet opens (BitChord's `PlayerFrost` lesson,
 * docs/ui-plan-liquid-glass.md phase 4). A still, not the live page: nothing behind re-blurs on every progress tick,
 * and it works on Android 11, where there is no live blur. [origin] is the window's top-left on screen.
 */
internal class WindowStill(val image: ImageBitmap, val windowSize: IntSize, val origin: IntOffset)

/** Frost needs glass on, and Reduce transparency and Increase contrast off. */
@Composable
internal fun frostOn(): Boolean = LocalGlass.current.let { it.tier != GlassTier.SOLID && !it.reduceTransparency && !it.increaseContrast }

/**
 * The still for an overlay that is up while [enabled]; null until it is taken, if it can't be, or when not [enabled].
 * The requested window region is downsampled and box-blurred once for the life of the overlay.
 */
@Composable
internal fun rememberWindowStill(enabled: Boolean, bounds: IntRect? = null, radius: Int = 3): WindowStill? {
    val scale = 8
    val view = LocalView.current
    var still by remember { mutableStateOf<WindowStill?>(null) }
    LaunchedEffect(enabled) {
        still = null
        if (!enabled) return@LaunchedEffect
        val window = view.context.findActivity()?.window ?: return@LaunchedEffect
        val decor = window.decorView
        if (decor.width <= 0 || decor.height <= 0) return@LaunchedEffect
        val at = IntArray(2).also(decor::getLocationOnScreen)
        val frame = IntRect(IntOffset(at[0], at[1]), IntSize(decor.width, decor.height))
        val crop = frostArea(frame, bounds, radius * scale) ?: return@LaunchedEffect
        val source = Rect(crop.left - frame.left, crop.top - frame.top, crop.right - frame.left, crop.bottom - frame.top)
        val bitmap = Bitmap.createBitmap((crop.width / scale).coerceAtLeast(1), (crop.height / scale).coerceAtLeast(1),
            Bitmap.Config.ARGB_8888)
        val copied = suspendCancellableCoroutine { done ->
            Trace.beginSection("Evanna:overlayFrostCopy")
            try {
                PixelCopy.request(window, source, bitmap, { result -> if (done.isActive) done.resume(result == PixelCopy.SUCCESS) },
                    Handler(Looper.getMainLooper()))
            } catch (_: IllegalArgumentException) {
                if (done.isActive) done.resume(false)
            } finally {
                Trace.endSection()
            }
        }
        if (copied) still = blurStill(bitmap, crop, radius)
    }
    return still.takeIf { enabled }
}

internal fun frostArea(window: IntRect, bounds: IntRect?, bleed: Int): IntRect? {
    if (window.width <= 0 || window.height <= 0) return null
    val area = bounds ?: return window
    if (area.width <= 0 || area.height <= 0 || !window.overlaps(area)) return null
    return IntRect(area.left - bleed, area.top - bleed, area.right + bleed, area.bottom + bleed).intersect(window)
}

@Composable
internal fun rememberDockStill(page: LayerBackdrop, changes: ReceiveChannel<Unit>, dockHeight: Int): State<WindowStill?> {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val configuration = LocalConfiguration.current
    val strip = rememberGraphicsLayer()
    return produceState<WindowStill?>(null, page, dockHeight, configuration, density, direction) {
        val power = view.context.getSystemService(PowerManager::class.java)
        fun canCapture() = view.isShown && view.windowVisibility == View.VISIBLE && power?.isInteractive == true
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            changes.receiveAsFlow().onStart { emit(Unit) }.collectLatest {
                value = null
                delay(140)
                if (!canCapture() || dockHeight <= 0) return@collectLatest
                val coordinates = page.layerCoordinates?.takeIf { it.isAttached } ?: return@collectLatest
                val at = coordinates.localToScreen(Offset.Zero)
                val size = page.graphicsLayer.size
                if (!at.isFinite || size.width <= 0 || size.height <= 0) return@collectLatest
                val downsample = 6
                val radius = 4
                val height = (dockHeight + downsample * radius).coerceAtMost(size.height)
                val top = size.height - height
                val crop = IntRect(IntOffset(at.x.roundToInt(), at.y.roundToInt() + top), IntSize(size.width, height))
                val sample = IntSize((crop.width / downsample).coerceAtLeast(1), (crop.height / downsample).coerceAtLeast(1))
                try {
                    Trace.beginSection("Evanna:dockFrostCapture")
                    try {
                        strip.record(density, direction, sample) {
                            scale(sample.width.toFloat() / crop.width, sample.height.toFloat() / crop.height, Offset.Zero) {
                                translate(top = -top.toFloat()) { drawLayer(page.graphicsLayer) }
                            }
                        }
                    } finally {
                        Trace.endSection()
                    }
                    val source = strip.toImageBitmap().asAndroidBitmap()
                    val still = blurStill(source, crop, radius)
                    if (canCapture()) value = still
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed snapshot leaves the normal tinted dock visible.
                }
            }
        }
    }
}

private suspend fun blurStill(source: Bitmap, crop: IntRect, radius: Int): WindowStill = withContext(Dispatchers.Default) {
    val bitmap = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) source
        else source.copy(Bitmap.Config.ARGB_8888, true)
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    boxBlur(pixels, bitmap.width, bitmap.height, radius)
    bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    WindowStill(bitmap.asImageBitmap(), IntSize(crop.width, crop.height), IntOffset(crop.left, crop.top))
}

/** Draws [still] where the window was, for a drawing whose top-left is at [topLeft] on screen. */
internal fun DrawScope.drawStill(still: WindowStill, topLeft: Offset, alpha: Float = 1f) {
    drawImage(still.image, IntOffset.Zero, IntSize(still.image.width, still.image.height),
        IntOffset((still.origin.x - topLeft.x).roundToInt(), (still.origin.y - topLeft.y).roundToInt()), still.windowSize,
        alpha = alpha, filterQuality = FilterQuality.Low)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

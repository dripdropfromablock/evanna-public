package com.evanna.player.library

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import com.evanna.player.EvannaDesign
import com.evanna.player.ui.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

/** Evanna's note mark: the missing-cover placeholder and the Library tab icon. Icon tints it. */
internal val musicNote: ImageVector = ImageVector.Builder(defaultWidth = 48.dp, defaultHeight = 48.dp,
    viewportWidth = 48f, viewportHeight = 48f).apply {
    // The note spans x 4..36 and y 7..45; shift it so it sits in the centre of icons and covers.
    group(translationX = 4f, translationY = -2f) {
        path(fill = androidx.compose.ui.graphics.SolidColor(Color.Black)) {
            moveTo(13f, 11f); lineTo(36f, 7f); lineTo(36f, 31f)
            curveTo(36f, 39f, 23f, 41f, 23f, 34f); curveTo(23f, 29f, 29f, 27f, 32f, 28f)
            lineTo(32f, 16f); lineTo(17f, 19f); lineTo(17f, 35f)
            curveTo(17f, 43f, 4f, 45f, 4f, 38f); curveTo(4f, 33f, 10f, 31f, 13f, 32f); close()
        }
    }
}.build()

@Composable
internal fun LibraryArtwork(id: String, revision: Int, modifier: Modifier = Modifier,
    shape: Shape = EvannaDesign.shapes.small, albumKey: String? = null, load: suspend () -> Bitmap?) {
    var bitmap by remember(id, revision) { mutableStateOf<Bitmap?>(null) }
    var loaded by remember(id, revision) { mutableStateOf(false) }
    LaunchedEffect(id, revision) {
        bitmap = try { load() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        loaded = true
    }
    ArtworkImage(bitmap, modifier, shape, albumKey, loading = albumKey != null && !loaded)
}

@Composable
internal fun ArtworkImage(bitmap: Bitmap?, modifier: Modifier = Modifier.size(56.dp),
    shape: Shape = EvannaDesign.shapes.small, albumKey: String? = null, loading: Boolean = false) {
    Box(modifier.clip(shape).background(EvannaDesign.colorScheme.surfaceContainerLow)
        .border(1.dp, EvannaDesign.colorScheme.outlineVariant.copy(alpha = 0.24f), shape), contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> {
                val image = remember(bitmap) { bitmap.asImageBitmap() }
                Image(image, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            loading -> Unit
            albumKey != null -> AlbumSleeve(albumKey)
            else -> Icon(musicNote, contentDescription = null, modifier = Modifier.fillMaxSize(0.45f),
                tint = EvannaDesign.colorScheme.onSurfaceVariant)
        }
    }
}

private val sleeveColors = listOf(
    Color(0xFF273A43) to Color(0xFF79999A),
    Color(0xFF45332F) to Color(0xFFC2866F),
    Color(0xFF373445) to Color(0xFF9A8EB0),
    Color(0xFF313E36) to Color(0xFF9CA183),
    Color(0xFF41372D) to Color(0xFFC1A478),
    Color(0xFF353D50) to Color(0xFF8297B6),
)

private fun sleeveSeed(albumKey: String): Int {
    val hash = albumKey.hashCode()
    return hash xor (hash ushr 16)
}

internal fun albumSleevePattern(albumKey: String): Int = (sleeveSeed(albumKey) ushr 7) % 3

@Composable
private fun AlbumSleeve(albumKey: String) {
    val (ground, ink) = sleeveColors[(sleeveSeed(albumKey) and Int.MAX_VALUE) % sleeveColors.size]
    val pattern = albumSleevePattern(albumKey)
    Box(Modifier.fillMaxSize().drawWithCache {
        val diagonal = if (pattern == 1) Path().apply {
            moveTo(0f, 0f)
            lineTo(size.width * 0.91f, 0f)
            lineTo(size.width * 0.29f, size.height)
            lineTo(0f, size.height)
            close()
        } else null
        onDrawBehind {
            drawRect(ground)
            when (pattern) {
                0 -> drawCircle(ink, radius = size.height * 0.54f, center = Offset(size.width * 0.19f, size.height * 0.46f))
                1 -> drawPath(checkNotNull(diagonal), ink)
                else -> {
                    drawRect(ink, size = Size(size.width * 0.72f, size.height * 0.39f))
                    drawRect(ink, topLeft = Offset(0f, size.height * 0.39f), size = Size(size.width * 0.38f, size.height * 0.61f))
                }
            }
        }
    }) {
        Box(Modifier.align(Alignment.BottomEnd).fillMaxSize(0.25f), contentAlignment = Alignment.Center) {
            Icon(musicNote, contentDescription = null, modifier = Modifier.fillMaxSize(0.56f), tint = Color(0xFFF2EEE5))
        }
    }
}

package com.evanna.player.library

import android.graphics.Bitmap
import android.os.Build
import android.util.LruCache
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.flow.drop
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp as lerpDp
import com.evanna.player.*
import com.evanna.player.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

private const val CAROUSEL_ALBUM_BATCH = 48
private const val CAROUSEL_FLING_PAGES = 12
private val CarouselCoverShape = RoundedCornerShape(14.dp)
private const val CAROUSEL_BACKDROP_SIZE = 48

private class CarouselBackdrops {
    private val images = LruCache<AlbumIdentity, ImageBitmap>(16)
    private var changes by mutableIntStateOf(0)

    operator fun get(album: AlbumIdentity?): ImageBitmap? {
        changes // A newly decoded cover invalidates the backdrop drawing.
        return album?.let(images::get)
    }

    suspend fun prepare(album: AlbumIdentity, cover: Bitmap) {
        if (images.get(album) != null) return
        val blurred = withContext(Dispatchers.Default) {
            val size = CAROUSEL_BACKDROP_SIZE
            val thumbnail = Bitmap.createScaledBitmap(cover, size, size, true)
            val pixels = IntArray(size * size)
            thumbnail.getPixels(pixels, 0, size, 0, 0, size, size)
            boxBlur(pixels, size, size, radius = 3)
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
        images.put(album, blurred)
        changes++
    }
}

internal data class NowPlayingMark(val libraryId: String, val playing: Boolean) {
    fun matches(song: LibrarySong) = song.id == libraryId
}

/**
 * The line under a track in an album: nothing when the album's own artist made it, "feat. …" when they are joined by
 * guests ("Yeat, Gunna" on a Yeat album), and the artist as it is when someone else made it.
 */
internal fun trackGuests(artist: String?, albumArtist: String?): String? {
    val who = artist?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val main = albumArtist?.trim()?.takeIf { it.isNotEmpty() } ?: return who
    if (who.equals(main, ignoreCase = true)) return null
    for (join in listOf(", ", " & ", " x ", " feat. ", " ft. ", " featuring ", " with ", "; ", " / ")) {
        if (who.length > main.length + join.length && who.startsWith(main + join, ignoreCase = true)) {
            return "feat. " + who.substring(main.length + join.length).trim()
        }
    }
    return who
}

/** "2023 · 22 songs · 1 h 12 min"; the length only once every track's length is known. */
internal fun albumInfoLine(year: Int?, songs: Int, lengthMs: Long?): String = listOfNotNull(
    year?.toString(), if (songs == 1) "1 song" else "$songs songs", lengthMs?.takeIf { it > 0 }?.let(::albumLength),
).joinToString(" · ")

/** An album's length to the nearest minute: "38 min", "1 h", "1 h 12 min". */
internal fun albumLength(ms: Long): String {
    val minutes = (ms + 30_000) / 60_000
    return when {
        minutes < 60 -> "$minutes min"
        minutes % 60 == 0L -> "${minutes / 60} h"
        else -> "${minutes / 60} h ${minutes % 60} min"
    }
}

/**
 * Where the carousel last came to rest. The album itself is kept, not only its place in the list: a scan that adds or
 * drops an album ahead of it shifts every place, and the place alone would then open on a neighbour.
 */
internal data class CarouselPlace(val album: AlbumIdentity?, val index: Int)

private val CarouselPlaceSaver = listSaver<CarouselPlace, Any?>(
    save = { listOf(it.index, it.album != null, it.album?.title, it.album?.albumArtist) },
    restore = { CarouselPlace(if (it[1] == true) AlbumIdentity(it[2] as String?, it[3] as String?) else null, it[0] as Int) },
)

/** The album to open on: where the saved album sits now ([found]), or its old place once it is gone. */
internal fun carouselStartAlbum(place: CarouselPlace, found: Int?, count: Int): Int =
    (found ?: place.index).coerceIn(0, (count - 1).coerceAtLeast(0))

private class CarouselCatalog(val albums: LibraryGroupPage, val start: Int)

internal fun carouselAlbumIndex(page: Int, count: Int): Int = Math.floorMod(page, count)

internal fun carouselStartPage(index: Int, count: Int): Int =
    if (count <= 1) 0 else (Int.MAX_VALUE / 2 / count) * count + index

internal fun carouselPageForAlbum(page: Int, album: Int, count: Int): Int {
    val forward = Math.floorMod(album - carouselAlbumIndex(page, count), count)
    val backward = forward - count
    val candidates = listOf(page.toLong() + forward, page.toLong() + backward)
    return candidates.filter { it in 0 until Int.MAX_VALUE.toLong() }.minBy { abs(it - page) }.toInt()
}

internal fun randomCarouselAlbum(current: Int, count: Int, random: Random = Random.Default): Int? {
    if (count < 2) return null
    val draw = random.nextInt(count - 1)
    return if (draw >= current) draw + 1 else draw
}

private fun LibraryGroup.identity() = AlbumIdentity(value, albumArtist)

private data class CarouselSelection(
    val album: AlbumIdentity,
    val tracks: LibraryPage,
    val summary: AlbumSummary,
    val editions: List<AlbumEdition>,
)

private data class CarouselCover(val bitmap: Bitmap?)

private suspend fun <T> readCarousel(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

@Composable
internal fun CarouselScreen(
    bottomInset: Dp,
    onLibrary: () -> Unit,
    onSelect: (LibraryContextRequest, (Boolean) -> Unit) -> Unit,
    onAdd: (String, (Boolean) -> Unit) -> Unit,
    onPlayNext: (String, (Boolean) -> Unit) -> Unit,
    onPlaylistSong: (String) -> Unit,
    nowPlaying: NowPlayingMark? = null,
    onScrolled: () -> Unit = {},
    onEditAlbum: (AlbumIdentity) -> Unit = {},
) {
    val context = LocalContext.current
    val database = remember(context) { LocalLibrary.database(context) }
    val artwork = remember(context) { LocalLibrary.artwork(context) }
    val revision = LocalLibrary.scansFinished
    val active = !LocalCovered.current
    var retry by remember { mutableIntStateOf(0) }
    var savedEditions by rememberSaveable { mutableStateOf<Map<String, String>>(emptyMap()) }
    var place by rememberSaveable(stateSaver = CarouselPlaceSaver) { mutableStateOf(CarouselPlace(null, 0)) }
    var catalog by remember(revision, retry) { mutableStateOf<Result<CarouselCatalog>?>(null) }
    LaunchedEffect(active, revision, retry) {
        if (active && catalog == null) {
            val saved = place
            catalog = readCarousel {
                withContext(Dispatchers.IO) {
                    val albums = database.groups(LibraryGroupKind.ALBUM, limit = CAROUSEL_ALBUM_BATCH)
                    val found = saved.album?.let(database::albumIndex)
                    CarouselCatalog(albums, carouselStartAlbum(saved, found, albums.total))
                }
            }
        }
    }
    val loaded = catalog?.getOrNull()
    val albums = loaded?.albums
    if (loaded != null && albums != null && albums.total > 0) {
        key(revision, albums.total) {
            CarouselBrowser(database, artwork, albums, revision, active, loaded.start, { place = it },
                bottomInset, onSelect, onAdd, onPlayNext, onPlaylistSong, nowPlaying, onScrolled, onEditAlbum, savedEditions,
                onChooseEdition = { album ->
                    savedEditions = LinkedHashMap(savedEditions).apply {
                        // shortcut: keep recent choices within the saved-state size budget; persist them if older choices are needed.
                        val key = album.copy(edition = null).key
                        remove(key)
                        album.edition?.let { put(key, it) }
                        if (size > 32) remove(keys.first())
                    }
                })
        }
    } else {
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(bottom = bottomInset)) {
            CarouselHeader(enabled = false, onRoll = {})
            Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    catalog == null -> Text("Loading albums…")
                    albums == null -> {
                        Text("Couldn't load albums.")
                        TextButton(onClick = { retry++ }) { Text("Try again") }
                    }
                    else -> {
                        Text("Your albums will appear here.")
                        TextButton(onClick = onLibrary) { Text("Open Library") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CarouselBrowser(
    database: LibraryDatabase, artwork: EmbeddedArtwork, albums: LibraryGroupPage, revision: Int,
    active: Boolean, initialAlbum: Int, onSettled: (CarouselPlace) -> Unit, bottomInset: Dp,
    onSelect: (LibraryContextRequest, (Boolean) -> Unit) -> Unit,
    onAdd: (String, (Boolean) -> Unit) -> Unit, onPlayNext: (String, (Boolean) -> Unit) -> Unit,
    onPlaylistSong: (String) -> Unit, nowPlaying: NowPlayingMark?, onScrolled: () -> Unit,
    onEditAlbum: (AlbumIdentity) -> Unit, savedEditions: Map<String, String>, onChooseEdition: (AlbumIdentity) -> Unit,
) {
    val count = albums.total
    val pager = rememberPagerState(initialPage = carouselStartPage(initialAlbum, count)) {
        if (count == 1) 1 else Int.MAX_VALUE
    }
    // A finger moving the covers tells the app, which then gives the clock's row to the covers.
    val swiped by pager.interactionSource.collectIsDraggedAsState()
    val latestScrolled by rememberUpdatedState(onScrolled)
    LaunchedEffect(swiped) { if (swiped) latestScrolled() }
    val scope = rememberCoroutineScope()
    val reducedMotion = scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val flingBehavior = PagerDefaults.flingBehavior(
        state = pager, pagerSnapDistance = PagerSnapDistance.atMost(if (reducedMotion) 1 else CAROUSEL_FLING_PAGES),
    )
    val pages = remember(albums) { mutableStateMapOf(0 to albums.groups) }
    val backdrops = remember(revision) { CarouselBackdrops() }
    val covers = remember(revision) { mutableStateMapOf<AlbumIdentity, CarouselCover>() }
    var metadataRetry by remember { mutableIntStateOf(0) }
    var metadataFailed by remember { mutableStateOf(false) }
    var rolling by remember { mutableStateOf(false) }
    var albumPicker by rememberSaveable { mutableStateOf(false) }
    var editionPicker by rememberSaveable { mutableStateOf(false) }
    val currentEditions by rememberUpdatedState(savedEditions)
    var selection by remember { mutableStateOf<CarouselSelection?>(null) }
    var failedAlbum by remember { mutableStateOf<AlbumIdentity?>(null) }
    var selectionRetry by remember { mutableIntStateOf(0) }
    var trackInfo by remember { mutableStateOf<LibrarySong?>(null) }
    var playbackFailed by remember { mutableStateOf(false) }
    var albumHeaderProgress by rememberSaveable { mutableFloatStateOf(0f) }
    val headerTravel = with(LocalDensity.current) { 136.dp.toPx() }

    fun batchFor(index: Int) = index / CAROUSEL_ALBUM_BATCH * CAROUSEL_ALBUM_BATCH
    fun nearbyBatches(index: Int) = (-CAROUSEL_FLING_PAGES..CAROUSEL_FLING_PAGES).mapTo(mutableSetOf()) {
        batchFor(carouselAlbumIndex(index + it, count))
    }
    fun albumAt(index: Int) = pages[batchFor(index)]?.getOrNull(index % CAROUSEL_ALBUM_BATCH)
    suspend fun loadBatches(batches: Set<Int>) {
        for (batch in batches) {
            if (batch !in pages) pages[batch] = withContext(Dispatchers.IO) {
                database.groups(LibraryGroupKind.ALBUM, limit = CAROUSEL_ALBUM_BATCH, offset = batch).groups
            }
        }
    }

    val settledIndex = carouselAlbumIndex(pager.settledPage, count)
    fun selectedAlbum(group: LibraryGroup) = group.identity().let { it.copy(edition = currentEditions[it.key]) }
    val centered = albumAt(settledIndex)
    val centeredAlbum = centered?.let(::selectedAlbum)
    val trackList = key(centeredAlbum) { rememberLazyListState() }
    val listScrolled by trackList.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(listScrolled) { if (listScrolled) latestScrolled() }
    suspend fun animateHeaderTo(target: Float) {
        if (target > 0f && (rolling || pager.isScrollInProgress || selection?.album != centeredAlbum)) return
        if (target != albumHeaderProgress) animate(albumHeaderProgress, target, animationSpec = EvannaMotion.exit) { value, _ ->
            albumHeaderProgress = value
        }
    }
    fun moveHeader(delta: Float): Offset {
        if (rolling || pager.isScrollInProgress) return Offset.Zero
        if (delta < 0f && selection?.album != centeredAlbum) return Offset.Zero
        if (delta > 0f && trackList.canScrollBackward) return Offset.Zero
        val before = albumHeaderProgress
        albumHeaderProgress = (before - delta / headerTravel).coerceIn(0f, 1f)
        return Offset(0f, (before - albumHeaderProgress) * headerTravel)
    }
    suspend fun settleHeader(velocity: Float) {
        val progress = albumHeaderProgress
        if (progress == 0f || trackList.canScrollBackward) return
        val target = when {
            velocity > 0f -> 0f
            velocity < 0f || progress >= 0.5f -> 1f
            else -> 0f
        }
        animateHeaderTo(target)
    }
    val headerDrag = rememberDraggableState { moveHeader(it) }
    val headerScroll = remember(headerTravel, trackList, pager) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y < 0f) moveHeader(available.y) else Offset.Zero

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y > 0f) moveHeader(available.y) else Offset.Zero

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (albumHeaderProgress in 0f..<1f && available.y < 0f) settleHeader(available.y)
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                settleHeader(available.y)
                return Velocity.Zero
            }
        }
    }
    LaunchedEffect(trackList) {
        var scrolledPastTop = false
        snapshotFlow { trackList.canScrollBackward to trackList.isScrollInProgress }.collectLatest { (scrolled, moving) ->
            if (scrolled) scrolledPastTop = true
            else if (!moving && scrolledPastTop) {
                animateHeaderTo(0f)
                scrolledPastTop = false
            }
        }
    }
    LaunchedEffect(active, metadataRetry) {
        if (!active) return@LaunchedEffect
        snapshotFlow {
            nearbyBatches(carouselAlbumIndex(pager.currentPage, count)) + batchFor(carouselAlbumIndex(pager.settledPage, count))
        }.collectLatest { wanted ->
            metadataFailed = readCarousel { loadBatches(wanted) }.isFailure
            if (!rolling) (pages.keys - wanted).forEach { pages.remove(it) }
        }
    }
    LaunchedEffect(active, settledIndex, centeredAlbum) {
        // Saved once the album has loaded, so a page still loading never wipes the album kept before it.
        if (active && centeredAlbum != null) onSettled(CarouselPlace(centeredAlbum, settledIndex))
    }
    // A tick each time a new album comes to rest in the middle.
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.drop(1).collect {
            haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
        }
    }
    LaunchedEffect(active, centeredAlbum, selectionRetry) {
        val album = centeredAlbum ?: return@LaunchedEffect
        if (!active || selection?.album == album) return@LaunchedEffect
        failedAlbum = null
        readCarousel {
            withContext(Dispatchers.IO) {
                val editions = database.albumEditions(album)
                val validAlbum = album.takeIf { album.edition == null || editions.any { it.album == album } }
                    ?: album.copy(edition = null)
                CarouselSelection(validAlbum, database.page(filter = validAlbum.filter()), database.albumSummary(validAlbum), editions)
            }
        }.onSuccess {
            selection = it
            if (it.album != album) onChooseEdition(it.album)
        }.onFailure { failedAlbum = album }
    }

    LaunchedEffect(active, revision) {
        if (!active) return@LaunchedEffect
        snapshotFlow {
            val page = pager.currentPage
            listOf(page, pager.settledPage, page - 1, page + 1)
                .filter { it in 0 until pager.pageCount }
                .mapNotNull { albumAt(carouselAlbumIndex(it, count))?.let(::selectedAlbum) }.distinct()
        }.collectLatest { wanted ->
            (covers.keys - wanted.toSet()).forEach(covers::remove)
            for (album in wanted) {
                if (album !in covers) {
                    covers[album] = CarouselCover(readCarousel { artwork.album(album, ArtworkSize.MEDIUM) }.getOrNull())
                }
                covers[album]?.bitmap?.let { backdrops.prepare(album, it) }
            }
        }
    }

    fun playFocusedAlbum(page: Int): Boolean {
        if (!active || rolling || albumHeaderProgress > 0f || pager.isScrollInProgress ||
            page != pager.settledPage || LocalLibrary.scanning || LocalLibrary.managingFolders) return false
        val album = albumAt(carouselAlbumIndex(page, count))?.let(::selectedAlbum) ?: return false
        val filter = album.filter()
        onSelect(LibraryContextRequest(filter, null, LibraryContextAction.PLAY_FIRST)) { success ->
            if (!success) playbackFailed = true
        }
        return true
    }

    fun moveTo(page: Int) {
        if (!active || rolling || page !in 0 until pager.pageCount || page == pager.currentPage) return
        scope.launch {
            if (reducedMotion) pager.scrollToPage(page)
            else pager.animateScrollToPage(page, animationSpec = EvannaMotion.enter)
        }
    }
    fun goToAlbum(album: AlbumIdentity) {
        albumPicker = false
        scope.launch {
            readCarousel {
                val target = withContext(Dispatchers.IO) { database.albumIndex(album) }
                if (target != null) {
                    if (album.edition != null) onChooseEdition(album)
                    loadBatches(nearbyBatches(target))
                    albumHeaderProgress = 0f
                    pager.scrollToPage(carouselPageForAlbum(pager.currentPage, target, count))
                }
            }.onFailure { metadataFailed = true }
        }
    }
    fun roll() {
        val target = randomCarouselAlbum(settledIndex, count) ?: return
        if (!active || rolling || pager.isScrollInProgress || albumHeaderProgress > 0f) return
        rolling = true
        scope.launch {
            try {
                val ready = readCarousel { loadBatches(nearbyBatches(target)) }.isSuccess
                if (!ready) {
                    metadataFailed = true
                    return@launch
                }
                val page = carouselPageForAlbum(pager.currentPage, target, count)
                if (reducedMotion) pager.scrollToPage(page)
                else pager.animateScrollToPage(page, animationSpec = tween(620))
            } finally {
                rolling = false
                val keep = nearbyBatches(carouselAlbumIndex(pager.currentPage, count)) +
                    batchFor(carouselAlbumIndex(pager.settledPage, count))
                (pages.keys - keep).forEach { pages.remove(it) }
            }
        }
    }

    val look = LocalLookStyle.current.look
    val centeredCover = centeredAlbum?.let(covers::get)
    var accent by remember(revision) { mutableStateOf<Color?>(null) }
    var themedAlbum by remember(revision) { mutableStateOf<AlbumIdentity?>(null) }
    LaunchedEffect(active, centeredAlbum, centeredCover) {
        if (!active || centeredAlbum == null || centeredCover == null) return@LaunchedEffect
        accent = centeredCover.bitmap?.let { cover -> withContext(Dispatchers.Default) { sampleArtworkAccent(cover) } }
        themedAlbum = centeredAlbum
    }
    val theme = remember(look, accent) { look.colors.withArtwork(accent, look.dark, surfaceTint = 0.12f) }
    val heroColor by animateColorAsState(
        accent?.let { lerp(theme.background, it, if (look.dark) 0.21f else 0.12f) } ?: theme.background,
        EvannaMotion.ambient, label = "Carousel backdrop",
    )
    val cardColor by animateColorAsState(theme.surfaceContainerHigh, EvannaMotion.ambient, label = "Carousel cards")
    val listColor by animateColorAsState(theme.surfaceContainer, EvannaMotion.ambient, label = "Carousel track list")
    val visibleSelection = selection?.takeIf { it.album == centeredAlbum }
    val sideways = sidewaysPhone()
    // On its side there is no expanding cover; an upright one left open would hold Play and the dice back.
    LaunchedEffect(sideways) { if (sideways) albumHeaderProgress = 0f }
    // The backdrop keeps the last album's cover while the next one is still being read, so it never flashes gray.
    var backdropCover by remember(revision) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(centeredCover) { if (centeredCover != null) backdropCover = centeredCover.bitmap }
    // On its side everything sits on Now Playing's dark moving backdrop, so it takes Now Playing's dark colours in every look.
    val sidewaysColors = remember(accent) { playerColorScheme(accent) }
    val rollEnabled = count > 1 && active && !rolling && !pager.isScrollInProgress

    fun Modifier.albumsSemantics(expandable: Boolean) = clearAndSetSemantics {
        contentDescription = centered?.let {
            listOfNotNull(it.value ?: "Unknown album", it.artist ?: it.albumArtist).joinToString(", ")
        } ?: "Albums"
        stateDescription = "Album ${settledIndex + 1} of $count"
        if (!rolling) customActions = buildList {
            if (count > 1) {
                add(CustomAccessibilityAction("Previous album") { moveTo(pager.settledPage - 1); true })
                add(CustomAccessibilityAction("Next album") { moveTo(pager.settledPage + 1); true })
            }
            if (active && centered != null && !pager.isScrollInProgress &&
                !LocalLibrary.scanning && !LocalLibrary.managingFolders) {
                add(CustomAccessibilityAction("Play album from first track") { playFocusedAlbum(pager.settledPage) })
            }
            if (expandable) add(CustomAccessibilityAction("Expand album artwork") {
                scope.launch { animateHeaderTo(1f) }
                true
            })
        }
    }
    val albumTracks: @Composable (Modifier, (@Composable (String) -> Unit)?) -> Unit = { listModifier, header ->
        val colors = EvannaDesign.colorScheme
        if (metadataFailed) {
            TextButton(onClick = { metadataRetry++ }) { Text("Retry loading albums") }
        }
        if (!LocalLibrary.statusIsIdle) {
            Text(LocalLibrary.status, style = EvannaDesign.typography.bodySmall, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp))
        }
        when {
            visibleSelection == null && centeredAlbum != null && failedAlbum == centeredAlbum ->
                TextButton(onClick = { selectionRetry++ }) { Text("Retry loading tracks") }
            visibleSelection == null -> Text("Loading tracks…", modifier = Modifier.padding(vertical = 12.dp))
            else -> key(visibleSelection.album.key) {
                CarouselTracks(visibleSelection, nowPlaying, database, active, bottomInset, scope, trackList,
                    listModifier, onSelect, onAdd, onPlayNext, onPlaylistSong, { trackInfo = it }, { playbackFailed = true },
                    onChooseEdition = { editionPicker = true }, onEditAlbum = onEditAlbum, header = header)
            }
        }
    }

    // On its side the album's name, artist and "2023 · 22 songs" line lead the track list, with the dice beside them.
    val sidewaysHeader: @Composable (String) -> Unit = { info ->
        val colors = EvannaDesign.colorScheme
        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(centered?.let { it.value ?: "Unknown album" }.orEmpty(), style = EvannaDesign.typography.titleLarge,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = active && !rolling, role = Role.Button,
                        onClickLabel = "Go to album") { albumPicker = true }.semantics { heading() })
                Text((centered?.artist ?: centered?.albumArtist).orEmpty(), style = EvannaDesign.typography.bodyLarge,
                    color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(info, style = EvannaDesign.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            }
            IconButton(onClick = ::roll, enabled = rollEnabled, colors = IconButtonDefaults.iconButtonColors(colors.onSurfaceVariant)) {
                Icon(PlayerIcons.Dice, "Random album", Modifier.size(18.dp))
            }
        }
    }

    ProvideEvannaColors(if (sideways) sidewaysColors else theme.copy(surfaceContainer = listColor, surfaceContainerHigh = cardColor)) {
        // On its side (docs/mockups/carousel-sideways-v2.html): the albums scroll up and down on the left, one big cover at
        // a time with the ones above and below peeking out, and the album's tracks sit on the right, straight on the
        // backdrop. Behind both, Now Playing's blurred cover moves for a few seconds each time a new album settles.
        if (sideways) Box(Modifier.fillMaxSize()) {
            PlayerBackdrop(backdropCover, look == EvannaLook.APPLE_LIGHT, Modifier.matchParentSize())
            Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
                // The covers run on under the dock, so when scrolling sends it away the next one shows to the bottom edge.
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                    val room = maxHeight - bottomInset
                    val side = minOf(room * 0.72f, maxWidth - 32.dp, 304.dp)
                    VerticalPager(
                        state = pager,
                        modifier = Modifier.fillMaxSize().clipToBounds().albumsSemantics(expandable = false),
                        userScrollEnabled = active && count > 1 && !rolling,
                        // No gap: the covers either side shrink, which leaves the space between them.
                        contentPadding = PaddingValues(top = (room - side) / 2, bottom = (room - side) / 2 + bottomInset),
                        pageSize = PageSize.Fixed(side),
                        flingBehavior = flingBehavior,
                        beyondViewportPageCount = 1,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) { page ->
                        val group = albumAt(carouselAlbumIndex(page, count))
                        val pageOffset = remember(pager, page) {
                            { ((page - pager.currentPage) - pager.currentPageOffsetFraction).coerceIn(-3f, 3f) }
                        }
                        val album = group?.let(::selectedAlbum)
                        CarouselAlbumCard(album, album?.let(covers::get), side,
                            pageOffset = pageOffset, modifier = Modifier.graphicsLayer {
                                if (!reducedMotion) {
                                    val scale = 1f - abs(pageOffset()).coerceAtMost(1f) * 0.14f
                                    scaleX = scale
                                    scaleY = scale
                                }
                            }, onClick = { moveTo(page) },
                            onDoubleClick = if (page == pager.settledPage) ({ playFocusedAlbum(page) }) else null)
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight().padding(start = 4.dp, end = 16.dp)) {
                    albumTracks(Modifier, sidewaysHeader)
                }
            }
        } else BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(heroColor, listColor)))) {
            CarouselArtworkBackdrop(pager, backdrops, themedAlbum,
                albumAtPage = { albumAt(carouselAlbumIndex(it, count))?.let(::selectedAlbum) },
                modifier = Modifier.matchParentSize())
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                0f to heroColor.copy(alpha = if (look.dark) 0.70f else 0.80f),
                0.38f to heroColor.copy(alpha = if (look.dark) 0.54f else 0.69f),
                0.74f to listColor.copy(alpha = 0.88f),
                1f to listColor,
            )))
            // Wider than tall (a tablet on its side), covers are smaller so the album's details still show above the dock.
            val cardWidth = minOf(maxWidth * 0.64f, maxHeight * (if (maxWidth > maxHeight) 0.34f else 0.42f), 304.dp)
            val centerPadding = (maxWidth - cardWidth) / 2
            val fontScale = LocalDensity.current.fontScale
            val captionHeight = maxOf(56.dp, 46.dp * fontScale)
            val cardHeight = cardWidth + captionHeight
            val browseHeight = cardHeight + 66.dp
            val pinnedHeight = minOf(maxWidth, maxHeight * 0.43f, 380.dp)
            val progress = albumHeaderProgress
            val headerWidth = lerpDp(cardWidth, maxWidth, progress)
            val headerHeight = lerpDp(cardHeight, pinnedHeight, progress)
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                Box(Modifier.fillMaxWidth().height(lerpDp(browseHeight, pinnedHeight, progress)).clipToBounds()
                    .draggable(headerDrag, Orientation.Vertical, enabled = active && !rolling,
                        onDragStarted = { latestScrolled() }, onDragStopped = { settleHeader(it) })) {
                    if (progress < 1f) Column(Modifier.fillMaxWidth().graphicsLayer { alpha = 1f - progress }
                        .then(if (progress > 0f) Modifier.clearAndSetSemantics {} else Modifier)) {
                        CarouselHeader(enabled = progress == 0f && count > 1 && active && !rolling && !pager.isScrollInProgress,
                            onRoll = ::roll, onJump = { albumPicker = true }.takeIf { active && !rolling })
                        HorizontalPager(
                            state = pager,
                            modifier = Modifier.fillMaxWidth().clipToBounds().albumsSemantics(expandable = true),
                            userScrollEnabled = progress == 0f && active && count > 1 && !rolling,
                            contentPadding = PaddingValues(horizontal = centerPadding, vertical = 9.dp),
                            pageSize = PageSize.Fixed(cardWidth),
                            pageSpacing = 8.dp,
                            flingBehavior = flingBehavior,
                            beyondViewportPageCount = 1,
                        ) { page ->
                            val group = albumAt(carouselAlbumIndex(page, count))
                            val pageOffset = remember(pager, page) {
                                { ((page - pager.currentPage) - pager.currentPageOffsetFraction).coerceIn(-3f, 3f) }
                            }
                            val album = group?.let(::selectedAlbum)
                            CarouselAlbumCard(album, album?.let(covers::get), cardWidth,
                                pageOffset = pageOffset, modifier = Modifier.graphicsLayer {
                                if (progress > 0f && page == pager.settledPage) alpha = 0f
                                if (!reducedMotion) {
                                    // Cover Flow: the covers either side turn to face the middle and step back.
                                    val offset = pageOffset()
                                    val distance = abs(offset)
                                    val scale = 1f - distance.coerceAtMost(2f) * 0.1f
                                    scaleX = scale
                                    scaleY = scale
                                    rotationY = -offset.coerceIn(-1f, 1f) * 38f
                                    cameraDistance = size.width * 4f
                                }
                            }, onClick = { if (progress == 0f) moveTo(page) },
                                onDoubleClick = if (page == pager.settledPage) ({ playFocusedAlbum(page) }) else null)
                        }
                        CarouselCaption(centered, captionHeight)
                    }
                    if (progress > 0f) {
                        ExpandingCarouselAlbum(
                            centered, centeredAlbum, centeredCover, progress, captionHeight,
                            coverHeight = lerpDp(cardWidth, pinnedHeight, progress),
                            modifier = Modifier.align(Alignment.TopCenter).offset(y = lerpDp(57.dp, 0.dp, progress))
                                .width(headerWidth).height(headerHeight).semantics {
                                    if (!trackList.canScrollBackward) customActions = listOf(
                                        CustomAccessibilityAction("Show carousel") {
                                            scope.launch { animateHeaderTo(0f) }
                                            true
                                        },
                                    )
                                },
                        )
                    }
                }
                Column(Modifier.fillMaxWidth().weight(1f).background(Brush.verticalGradient(
                    0f to listColor.copy(alpha = progress),
                    0.34f to listColor.copy(alpha = 0.66f),
                    1f to listColor.copy(alpha = 0.88f),
                )).padding(horizontal = 16.dp)) {
                    // Play, Shuffle and the album line lead the list; the title stays under the covers above.
                    albumTracks(Modifier.nestedScroll(headerScroll), null)
                }
            }
        }
        if (active && albumPicker) CarouselAlbumPicker(database, nowPlaying?.libraryId, { albumPicker = false }, ::goToAlbum)
        if (active && editionPicker && visibleSelection != null) {
            AlbumEditionPicker(visibleSelection.album, visibleSelection.editions, { editionPicker = false }) { album ->
                editionPicker = false
                onChooseEdition(album)
            }
        }
        trackInfo?.let { song -> LibraryTrackInfo(song) { trackInfo = null } }
        if (playbackFailed) AlertDialog(onDismissRequest = { playbackFailed = false },
            title = { Text("Couldn't open song") },
            text = { Text("Check folder access and reconnect playback controls, then try again.") },
            confirmButton = { TextButton(onClick = { playbackFailed = false }) { Text("OK") } })
    }
}

@Composable
private fun CarouselArtworkBackdrop(
    pager: PagerState, backdrops: CarouselBackdrops, settled: AlbumIdentity?,
    albumAtPage: (Int) -> AlbumIdentity?, modifier: Modifier,
) {
    Canvas(modifier) {
        val fraction = pager.currentPageOffsetFraction
        val page = pager.currentPage
        val neighbor = if (fraction < 0f) page - 1 else page + 1
        val current = backdrops[albumAtPage(page)] ?: backdrops[settled]
        val incoming = if (fraction != 0f && neighbor in 0 until pager.pageCount) backdrops[albumAtPage(neighbor)] else null
        val base = current ?: incoming ?: return@Canvas
        val target = IntSize(size.width.roundToInt(), size.height.roundToInt())
        drawImage(base, dstSize = target, filterQuality = FilterQuality.Medium)
        if (incoming != null && incoming !== base) {
            drawImage(incoming, dstSize = target, alpha = abs(fraction), filterQuality = FilterQuality.Medium)
        }
    }
}

@Composable
private fun CarouselHeader(enabled: Boolean, onRoll: () -> Unit, onJump: (() -> Unit)? = null) {
    val colors = EvannaDesign.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Carousel", modifier = Modifier.weight(1f).then(if (onJump == null) Modifier else
            Modifier.clickable(role = Role.Button, onClickLabel = "Go to album", onClick = onJump))
            .semantics { heading() }, style = EvannaDesign.typography.headlineSmall)
        IconButton(onClick = onRoll, enabled = enabled,
            colors = IconButtonDefaults.iconButtonColors(colors.onSurfaceVariant)) {
            Icon(PlayerIcons.Dice, "Random album", Modifier.size(18.dp))
        }
    }
}

@Composable
private fun CarouselAlbumPicker(database: LibraryDatabase, playingId: String?, onDismiss: () -> Unit, onAlbum: (AlbumIdentity) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val playing by produceState<AlbumIdentity?>(null, database, playingId) {
        value = readCarousel { withContext(Dispatchers.IO) { playingId?.let(database::albumForSong) } }.getOrNull()
    }
    val list = key(query) { rememberLazyListState() }
    var albums by remember(query) { mutableStateOf(emptyList<LibraryGroup>()) }
    var complete by remember(query) { mutableStateOf(false) }
    var failed by remember(query) { mutableStateOf(false) }
    LaunchedEffect(database, query, albums.size, complete, failed) {
        if (complete || failed) return@LaunchedEffect
        if (albums.isNotEmpty()) {
            snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }.first { it >= albums.lastIndex - 5 }
        }
        readCarousel {
            withContext(Dispatchers.IO) {
                database.groups(LibraryGroupKind.ALBUM, query, limit = CAROUSEL_ALBUM_BATCH, offset = albums.size)
            }
        }.onSuccess {
            albums = albums + it.groups
            complete = it.groups.isEmpty() || albums.size >= it.total
        }.onFailure { failed = true }
    }
    OutputSheet(onDismissRequest = onDismiss, shape = RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp),
        containerColor = EvannaDesign.colorScheme.surfaceContainer, scrimColor = Color.Black.copy(alpha = 0.45f),
        dragHandle = { close -> SheetHeader("Go to album", close) }, title = "Go to album") {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
            SearchField(query, { query = it.take(200) }, "Search albums", Modifier.fillMaxWidth())
            playing?.let { album ->
                SettingsLink("Playing album", value = album.title ?: "Unknown album") { onAlbum(album) }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), state = list) {
                itemsIndexed(albums, key = { _, item -> item.identity().key }) { _, album ->
                    SettingsLink(album.value ?: "Unknown album", value = album.artist ?: album.albumArtist) {
                        onAlbum(album.identity())
                    }
                }
                if (failed) item { TextButton(onClick = { failed = false }) { Text("Retry loading albums") } }
                else if (albums.isEmpty()) item {
                    Text(if (complete) "No matching albums" else "Loading albums…", Modifier.padding(vertical = 12.dp))
                }
            }
        }
    }
}

@Composable
internal fun AlbumEditionPicker(album: AlbumIdentity, editions: List<AlbumEdition>, onDismiss: () -> Unit,
    onEdition: (AlbumIdentity) -> Unit,
) {
    OutputSheet(onDismissRequest = onDismiss, shape = RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp),
        containerColor = EvannaDesign.colorScheme.surfaceContainer, scrimColor = Color.Black.copy(alpha = 0.45f),
        dragHandle = { close -> SheetHeader("Choose edition", close) }, title = "Choose edition") {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp).padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 12.dp)) {
            item {
                SettingsLink("All tracks", value = "Selected".takeIf { album.edition == null }) {
                    onEdition(album.copy(edition = null))
                }
            }
            itemsIndexed(editions, key = { _, edition -> edition.album.key }) { _, edition ->
                val detail = listOfNotNull(edition.year?.toString(), edition.format,
                    "Selected".takeIf { edition.album == album }).joinToString(" · ")
                SettingsLink(edition.folder, value = detail) { onEdition(edition.album) }
            }
        }
    }
}

/**
 * The centred album growing into the full-width cover at the top of its track list. It starts as the floating cover with
 * its caption under it, exactly as the carousel shows it, and ends edge to edge with the caption over the cover's foot.
 */
@Composable
private fun ExpandingCarouselAlbum(
    group: LibraryGroup?, album: AlbumIdentity?, loaded: CarouselCover?, progress: Float, captionHeight: Dp,
    coverHeight: Dp, modifier: Modifier,
) {
    val colors = EvannaDesign.colorScheme
    val listColor = colors.surfaceContainer
    val glass = 1f - progress
    val frame = RoundedCornerShape(14.dp * glass)
    val coverShape = RoundedCornerShape(14.dp * glass)
    val fade = Brush.verticalGradient(
        0f to Color.Transparent,
        0.24f to listColor.copy(alpha = progress * 0.16f),
        0.72f to listColor.copy(alpha = progress * 0.90f),
        1f to listColor.copy(alpha = progress),
    )
    Surface(modifier, shape = frame, color = lerp(Color.Transparent, listColor, progress)) {
        Box(Modifier.fillMaxSize()) {
            val coverModifier = Modifier.fillMaxWidth().height(coverHeight)
            val cover = loaded?.bitmap
            if (cover == null) ArtworkImage(null, coverModifier, coverShape, albumKey = album?.key, loading = loaded == null)
            else {
                val image = remember(cover) { cover.asImageBitmap() }
                Image(image, contentDescription = null, modifier = coverModifier.clip(coverShape), contentScale = ContentScale.Crop)
            }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .height(maxOf(coverHeight * 0.55f, captionHeight * 2f)).background(fade))
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = lerpDp(0.dp, 12.dp, progress))
                .height(captionHeight),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                CarouselAlbumLabel(group, heading = true)
            }
        }
    }
}

/**
 * One album in the carousel: the cover alone, floating on a soft shadow, with no card around it. Covers away from the
 * middle soften and darken; the centred album's title sits under the carousel ([CarouselCaption]).
 */
@Composable
private fun CarouselAlbumCard(
    album: AlbumIdentity?, loaded: CarouselCover?, width: Dp,
    pageOffset: () -> Float, modifier: Modifier, onClick: () -> Unit, onDoubleClick: (() -> Unit)?,
) {
    Box(modifier.width(width).aspectRatio(1f).shadow(14.dp, CarouselCoverShape, clip = false)
        .combinedClickable(interactionSource = null, indication = null,
            enabled = album != null, onClick = onClick, onDoubleClick = onDoubleClick)) {
        run {
            val dim = Modifier.drawWithContent {
                drawContent()
                val away = abs(pageOffset()).coerceAtMost(1f)
                if (away > 0.01f) drawRect(Color.Black.copy(alpha = 0.42f * away))
            }
            val cover = Modifier.fillMaxSize()
            val shown = loaded?.bitmap
            val albumKey = album?.key

            if (Build.VERSION.SDK_INT >= 31) {
                val density = LocalDensity.current
                val blurSteps = remember(density) {
                    List(8) { step ->
                        val radius = with(density) { (step * 0.25f).dp.toPx() }
                        if (step == 0) null else BlurEffect(radius, radius, TileMode.Clamp)
                    }
                }
                ArtworkImage(shown, cover.graphicsLayer {
                    val blurStep = ((abs(pageOffset()) - 0.15f) * 8f).roundToInt().coerceIn(0, blurSteps.lastIndex)
                    shape = CarouselCoverShape
                    clip = true
                    renderEffect = blurSteps[blurStep]
                }.then(dim), CarouselCoverShape, albumKey = albumKey, loading = loaded == null)
            } else {
                val soften by remember(pageOffset) { derivedStateOf { abs(pageOffset()) >= 0.60f } }
                val softened = remember(shown) {
                    shown?.takeIf { maxOf(it.width, it.height) > 112 }?.let {
                        val scale = 112f / maxOf(it.width, it.height)
                        Bitmap.createScaledBitmap(it, (it.width * scale).toInt().coerceAtLeast(1),
                            (it.height * scale).toInt().coerceAtLeast(1), true)
                    }
                }
                ArtworkImage(if (soften) softened ?: shown else shown, cover.clip(CarouselCoverShape).then(dim),
                    CarouselCoverShape, albumKey = albumKey, loading = loaded == null)
            }
        }
    }
}

/** The centred album's title and artist, under the carousel; it fades to the next album as one settles. */
@Composable
private fun CarouselCaption(group: LibraryGroup?, height: Dp) {
    Crossfade(group?.identity(), Modifier.fillMaxWidth().height(height), animationSpec = tween(160), label = "carousel caption") { shown ->
        val album = if (shown == group?.identity()) group else null
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (album != null) CarouselAlbumLabel(album, heading = true)
        }
    }
}

/** Title, then the artist in the cover's colour, both centred. */
@Composable
private fun CarouselAlbumLabel(group: LibraryGroup?, heading: Boolean = false) {
    Text(group?.let { it.value ?: "Unknown album" }.orEmpty(), style = EvannaDesign.typography.titleMedium,
        fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = if (heading) Modifier.semantics { heading() } else Modifier)
    Text((group?.artist ?: group?.albumArtist).orEmpty(), style = EvannaDesign.typography.bodyMedium,
        color = EvannaDesign.colorScheme.primary, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun CarouselTracks(
    selection: CarouselSelection, nowPlaying: NowPlayingMark?, database: LibraryDatabase, active: Boolean, bottomInset: Dp, scope: CoroutineScope,
    list: LazyListState, modifier: Modifier,
    onSelect: (LibraryContextRequest, (Boolean) -> Unit) -> Unit,
    onAdd: (String, (Boolean) -> Unit) -> Unit, onPlayNext: (String, (Boolean) -> Unit) -> Unit,
    onPlaylistSong: (String) -> Unit, onTrackInfo: (LibrarySong) -> Unit, onPlaybackFailed: () -> Unit,
    onChooseEdition: () -> Unit, onEditAlbum: (AlbumIdentity) -> Unit,
    /** On its side the album's name leads the list, given the "2023 · 22 songs" line to show under it. */
    header: (@Composable (info: String) -> Unit)? = null,
) {
    var songs by remember(selection) { mutableStateOf(selection.tracks.songs) }
    var total by remember(selection) { mutableIntStateOf(selection.tracks.total) }
    var failed by remember(selection) { mutableStateOf(false) }
    var retry by remember(selection) { mutableIntStateOf(0) }
    val filter = remember(selection.album) { selection.album.filter() }
    LaunchedEffect(active, songs.size, total, retry) {
        if (!active || songs.isEmpty() || songs.size >= total) return@LaunchedEffect
        snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }.first { it >= songs.lastIndex - 6 }
        readCarousel {
            withContext(Dispatchers.IO) { database.page(offset = songs.size, filter = filter) }
        }.onSuccess {
            songs = songs + it.songs
            total = if (it.songs.isEmpty()) songs.size else it.total
        }.onFailure { failed = true }
    }
    val colors = EvannaDesign.colorScheme
    val busy = LocalLibrary.scanning || LocalLibrary.managingFolders
    val fade = if (list.canScrollBackward) Modifier.graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
    }.drawWithCache {
        val edge = Brush.verticalGradient(listOf(Color.Transparent, Color.Black), endY = 24.dp.toPx())
        onDrawWithContent {
            drawContent()
            drawRect(edge, blendMode = BlendMode.DstIn)
        }
    } else Modifier
    val albumArtist = selection.album.albumArtist ?: selection.summary.displayArtist
    // The length shows once every track is loaded and has one.
    val lengthMs = if (songs.size >= total && songs.isNotEmpty() && songs.all { it.durationUs != null })
        songs.sumOf { it.durationUs ?: 0L } / 1000 else null
    val canPlay = active && !busy && songs.isNotEmpty()
    fun playAlbum(action: LibraryContextAction) = onSelect(LibraryContextRequest(filter, null, action)) { if (!it) onPlaybackFailed() }
    LazyColumn(modifier = modifier.then(fade), state = list, contentPadding = PaddingValues(bottom = bottomInset + 16.dp)) {
        item(key = "album actions") {
            val info = albumInfoLine(selection.summary.year, total, lengthMs)
            Column(Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalAlignment = if (header == null) Alignment.CenterHorizontally else Alignment.Start) {
                if (header != null) header(info)
                else Text(info, style = EvannaDesign.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                // Play is the one tinted control, in the cover's colour; Shuffle stays neutral.
                PlayShuffleButtons(enabled = canPlay, onPlay = { playAlbum(LibraryContextAction.PLAY_FIRST) },
                    onShuffle = { playAlbum(LibraryContextAction.SHUFFLE) }, modifier = Modifier.padding(top = if (header == null) 8.dp else 12.dp))
                if (selection.editions.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onChooseEdition, enabled = active) { Text("Choose edition") }
                        TextButton(onClick = { onEditAlbum(selection.album) }, enabled = canPlay) { Text("Edit tags") }
                    }
                }
            }
        }
        itemsIndexed(songs, key = { _, song -> song.id }) { index, song ->
            albumDiscHeading(songs, index, selection.summary)?.let { label ->
                Text(label, style = EvannaDesign.typography.titleSmall,
                    modifier = Modifier.padding(vertical = 8.dp).semantics { heading() })
            }
            val playingHere = nowPlaying?.matches(song) == true
            LibrarySongRow(song, enabled = active && !busy, scope = scope, onPlay = {
                onSelect(LibraryContextRequest(filter, song.id, LibraryContextAction.PLAY_FROM)) { if (!it) onPlaybackFailed() }
            }, onAdd = onAdd, onPlayNext = onPlayNext, onPlaylistSong = onPlaylistSong, onTrackInfo = { onTrackInfo(song) },
                swipeToQueue = true) {
                AlbumTrackCells(song, song.musicTags.trackNumber ?: (index + 1), albumArtist, nowPlaying?.playing?.takeIf { playingHere })
            }
            AlbumTrackDivider()
        }
        if (songs.isEmpty()) item { Text("No tracks in this album.", modifier = Modifier.padding(vertical = 12.dp)) }
        if (failed) item {
            TextButton(onClick = { failed = false; retry++ }) { Text("Retry loading more tracks") }
        }
    }
}

/**
 * One album track, the same on the Library's album page and the Carousel (docs/mockups/song-rows.html, A): the number,
 * or bars on the song that is playing; the title; guests only; the length. [playing] is null unless this song is the
 * one Now Playing shows, then whether it plays.
 */
@Composable
internal fun RowScope.AlbumTrackCells(song: LibrarySong, number: Int?, albumArtist: String?, playing: Boolean?) {
    val colors = EvannaDesign.colorScheme
    val here = playing != null
    Box(Modifier.width(28.dp).heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
        if (here) PlayingBars(playing == true, colors.primary,
            Modifier.semantics { contentDescription = if (playing == true) "Now playing" else "Paused" })
        else if (number != null) Text(number.toString(), style = EvannaType.playbackTime, color = colors.onSurfaceVariant, maxLines = 1,
            modifier = Modifier.semantics { contentDescription = "Track $number" })
    }
    Column(Modifier.weight(1f).padding(start = 8.dp)) {
        Text(song.title, style = EvannaDesign.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (here) colors.primary else Color.Unspecified, fontWeight = if (here) FontWeight.SemiBold else FontWeight.Medium)
        val guests = if (song.available) trackGuests(song.artist, albumArtist) else "Unavailable · reconnect or rescan"
        if (guests != null) Text(guests, style = EvannaDesign.typography.bodySmall, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    song.durationUs?.let { Text(playbackTime(it / 1000), style = EvannaType.playbackTime, color = colors.onSurfaceVariant,
        maxLines = 1, modifier = Modifier.padding(start = 6.dp)) }
}

/** The hairline under an album track, starting at the title. */
@Composable
internal fun AlbumTrackDivider(modifier: Modifier = Modifier) =
    HorizontalDivider(modifier.padding(start = 40.dp), color = EvannaDesign.colorScheme.outlineVariant.copy(alpha = 0.32f))

/** Three small bars in the cover's colour on the playing track: they move while it plays and rest while paused. */
@Composable
private fun PlayingBars(moving: Boolean, color: Color, modifier: Modifier = Modifier) {
    val rest = remember { listOf(mutableFloatStateOf(0.55f), mutableFloatStateOf(0.85f), mutableFloatStateOf(0.4f)) }
    // The clock only runs while the song plays, so a paused song costs no frames.
    val heights: List<State<Float>> = if (moving) {
        val beat = rememberInfiniteTransition(label = "playing bars")
        List(3) { i ->
            beat.animateFloat(0.25f, 1f, infiniteRepeatable(tween(420 + i * 130, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                label = "bar $i")
        }
    } else rest
    Canvas(modifier.size(16.dp, 14.dp)) {
        val bar = size.width / 5f
        for (i in 0..2) {
            val h = size.height * heights[i].value
            drawRoundRect(color, Offset(bar * 2 * i, size.height - h), androidx.compose.ui.geometry.Size(bar, h),
                androidx.compose.ui.geometry.CornerRadius(bar / 2))
        }
    }
}

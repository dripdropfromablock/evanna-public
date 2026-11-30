package com.evanna.player.soulseek

import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evanna.player.ActionRow
import com.evanna.player.BuildConfig
import com.evanna.player.EvannaDesign
import com.evanna.player.EvannaTheme
import com.evanna.player.PlayerIcons
import com.evanna.player.RowNoteStyle
import com.evanna.player.ScreenHeader
import com.evanna.player.SettingsCell
import com.evanna.player.SettingsSection
import com.evanna.player.SwitchRow
import com.evanna.player.applyEvannaSystemBars
import com.evanna.player.counted
import com.evanna.player.savedLook
import com.evanna.player.ui.Button
import com.evanna.player.ui.DropdownMenu
import com.evanna.player.ui.DropdownMenuItem
import com.evanna.player.ui.HorizontalDivider
import com.evanna.player.ui.Icon
import com.evanna.player.ui.IconButton
import com.evanna.player.ui.IconButtonDefaults
import com.evanna.player.ui.MenuSectionTitle
import com.evanna.player.ui.OutlinedTextField
import com.evanna.player.ui.SearchField
import com.evanna.player.ui.SingleChoiceSegmentedButtonRow
import com.evanna.player.ui.Surface
import com.evanna.player.ui.Switch
import com.evanna.player.ui.Text
import com.evanna.player.ui.TextButton
import com.evanna.player.webmusic.PeerSource
import com.evanna.player.webmusic.activeDownloadsIntent
import com.evanna.player.webmusic.rememberSearchFolderPicker
import com.evanna.player.webmusic.searchMusicFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

class SoulseekEngineActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var engine: NativeSoulseek? = null
    @Volatile private var cancelRequested = false
    @Volatile private var loginProfile: SoulseekLogin? = null

    companion object {
        internal const val SEARCH_QUERY = "soulseek-search-query"
        internal const val FIXTURE_PORT = "soulseek-fixture-port"
        internal const val FIXTURE_FOLDER = "soulseek-fixture-folder"
        private const val MAX_ALBUM_TRACKS = 100
        private const val MAX_QUERY_BYTES = 180
        private val QUERY_SPACES = Regex("\\s+")
        private var lastQuery = ""
    }

    @OptIn(ExperimentalLayoutApi::class)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SoulseekDownloads.load(applicationContext)
        val storedLogin = RememberedSoulseek(applicationContext)
        val request = intent.getStringExtra(SEARCH_QUERY)?.take(MAX_QUERY_BYTES)?.trim()?.takeIf { it.length >= 2 }
        val look = savedLook()
        applyEvannaSystemBars(look.dark)
        setContent { EvannaTheme(look) {
            val downloads by SoulseekDownloads.view.collectAsState()
            val liveSession by SoulseekDownloads.session.collectAsState()
            val waiting by SoulseekDownloads.waiting.collectAsState()
            val hasQueue = downloads.unfinished || waiting.isNotEmpty()
            val scope = rememberCoroutineScope()
            val focus = LocalFocusManager.current
            var adding by remember { mutableStateOf(false) }
            var metered by remember { mutableStateOf(SoulseekDownloads.allowMetered(applicationContext)) }
            var username by remember { mutableStateOf("") }
            var password by remember { mutableStateOf("") }
            var query by rememberSaveable { mutableStateOf(request ?: lastQuery) }
            var pendingQuery by rememberSaveable { mutableStateOf(request) }
            var searchOptions by rememberSaveable { mutableStateOf(false) }
            var settingsOpen by rememberSaveable { mutableStateOf(false) }
            var filtersOpen by rememberSaveable { mutableStateOf(false) }
            var artist by rememberSaveable { mutableStateOf("") }
            var albumTitle by rememberSaveable { mutableStateOf("") }
            var trackTitle by rememberSaveable { mutableStateOf("") }
            var resultFilter by rememberSaveable { mutableStateOf("") }
            var showAlbums by rememberSaveable { mutableStateOf(false) }
            var format by rememberSaveable { mutableIntStateOf(0) }
            var freeSlotsOnly by rememberSaveable { mutableStateOf(false) }
            var rememberLogin by remember { mutableStateOf(false) }
            var remembered by remember { mutableStateOf<SoulseekLogin?>(null) }
            var accountLoaded by remember { mutableStateOf(false) }
            var automaticAttempt by remember { mutableStateOf(false) }
            var connected by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            var busyText by remember { mutableStateOf("Working…") }
            var signingOut by remember { mutableStateOf(false) }
            var pendingTracks by remember { mutableStateOf<List<String>?>(null) }
            var message by remember { mutableStateOf("") }
            var files by remember { mutableStateOf(emptyList<JSONObject>()) }
            var albumFiles by remember { mutableStateOf<List<JSONObject>?>(null) }
            var selected by remember { mutableStateOf(emptySet<String>()) }
            var searchResults by remember { mutableStateOf(false) }
            var limitedResults by remember { mutableStateOf(false) }

            fun run(label: String = "Working…", action: () -> String) {
                if (busy) return
                busy = true
                busyText = label
                cancelRequested = false
                worker.execute {
                    val result = runCatching(action)
                    runOnUiThread {
                        if (!isDestroyed) {
                            busy = false
                            if (!cancelRequested) message = result.getOrElse { it.message ?: "Engine operation failed" }
                        }
                    }
                }
            }

            fun openDownloads(focus: PeerSource? = null) {
                startActivity(activeDownloadsIntent(this@SoulseekEngineActivity, focus))
                finish()
            }

            fun download(tracks: List<String>, folder: Uri) {
                if (busy || adding) return
                val client = engine ?: return
                val login = loginProfile ?: return
                val play = !hasQueue
                adding = true
                scope.launch {
                    try {
                        val id = withContext(Dispatchers.IO) {
                            SoulseekDownloads.enqueue(applicationContext, login, tracks.map(::JSONObject), folder)
                        }
                        SoulseekDownloads.startNext(this@SoulseekEngineActivity, SoulseekSession(client, login), id.takeIf { play })
                        openDownloads()
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        message = failure.message ?: "Could not add this download to the queue."
                    } finally { adding = false }
                }
            }

            val fixturePort = if (BuildConfig.DEBUG) intent.getIntExtra(FIXTURE_PORT, 0) else 0
            LaunchedEffect(fixturePort, downloads.loaded, downloads.readFailed) {
                if (!downloads.loaded && !downloads.readFailed) return@LaunchedEffect
                try {
                    remembered = withContext(Dispatchers.IO) { storedLogin.read() }?.takeIf { it.fixturePort == fixturePort }
                    rememberLogin = remembered != null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    message = "Could not read the saved Soulseek login. Sign in to continue."
                } finally {
                    accountLoaded = true
                }
            }

            fun connect(profile: SoulseekLogin, save: Boolean, fromStorage: Boolean) = run("Connecting to Soulseek…") {
                engine?.close()
                engine = null
                loginProfile = null
                val session = SoulseekDownloads.session.value
                val reused = session?.takeIf { it.login.matches(profile) && it.engine.retain() }?.engine
                if (reused == null && SoulseekDownloads.view.value.running) {
                    return@run "A Soulseek download is using another session. Try again when it pauses."
                }
                val client = reused ?: profile.open(applicationContext)
                engine = client
                val saved = try {
                    if (!cancelRequested && reused == null) client.request("login")
                    if (cancelRequested) return@run "Connection cancelled."
                    SoulseekDownloads.authenticated(applicationContext, profile, save)
                } catch (failure: Exception) {
                    client.close()
                    engine = null
                    if (fromStorage && failure.message == "Soulseek rejected the login") {
                        storedLogin.clear()
                        runOnUiThread { if (!isDestroyed) { remembered = null; rememberLogin = false } }
                        return@run "Soulseek rejected the saved login. Sign in again."
                    }
                    return@run if (failure.message == "Soulseek rejected the login") "Soulseek rejected the login."
                        else "Could not connect to Soulseek. Check your connection and try again."
                }
                loginProfile = profile
                runOnUiThread {
                    if (!cancelRequested && !isDestroyed) {
                        connected = true
                        if (save && saved) remembered = profile
                    }
                }
                if (saved) "Connected. Your account shares zero files." else "Connected. The login could not be saved."
            }

            LaunchedEffect(accountLoaded, downloads.loaded, downloads.running, liveSession, remembered, busy) {
                val saved = remembered ?: return@LaunchedEffect
                if (!accountLoaded || !downloads.loaded || automaticAttempt || connected || busy) return@LaunchedEffect
                if (downloads.running && liveSession?.login?.matches(saved) != true) return@LaunchedEffect
                automaticAttempt = true
                connect(saved, save = false, fromStorage = true)
            }

            fun signOut(profile: SoulseekLogin) {
                if (busy || adding) return
                signingOut = true
                run("Signing out…") {
                    val forgotten = runCatching { SoulseekDownloads.signOut(applicationContext, profile) }.isSuccess
                    if (forgotten) {
                        engine?.cancelIfUnshared()
                        engine?.close()
                        engine = null
                        loginProfile = null
                    }
                    runOnUiThread {
                        if (!isDestroyed) {
                            signingOut = false
                            if (forgotten) {
                                connected = false
                                remembered = null
                                rememberLogin = false
                                username = ""
                                password = ""
                                pendingQuery = null
                                intent.removeExtra(SEARCH_QUERY)
                                files = emptyList()
                                albumFiles = null
                                selected = emptySet()
                                searchResults = false
                            }
                        }
                    }
                    if (forgotten) "Signed out. Saved music and download progress were kept."
                    else "Could not finish signing out. Try again."
                }
            }

            fun search(search: String) {
                if (busy) return
                searchResults = false
                files = emptyList()
                albumFiles = null
                if (search.toByteArray(Charsets.UTF_8).size > MAX_QUERY_BYTES) {
                    message = "Search is too long. Shorten the artist, album or track terms."
                    return
                }
                run("Searching Soulseek…") {
                    val result = checkNotNull(engine).request("search", JSONObject().put("query", search).put("timeoutMs", 10_000))
                    val rows = result.getJSONArray("files")
                    val matches = (0 until rows.length()).map(rows::getJSONObject)
                        .sortedWith(compareByDescending<JSONObject> { it.hasFreeSlot() }.thenByDescending { it.optLong("speed") })
                        .distinctBy { it.getString("peer") to it.getString("path") }
                    if (BuildConfig.DEBUG && matches.isEmpty()) {
                        val counters = listOf("brokeredConnections", "receivedReplies", "rejectedReplies", "matchingReplies",
                            "advertisedFiles", "invalidPaths", "invalidSizes")
                        Log.d("EvannaSoulseek", counters.joinToString { "$it=${result.optInt(it)}" })
                    }
                    runOnUiThread {
                        if (!cancelRequested && !isDestroyed) {
                            files = matches
                            searchResults = true
                            limitedResults = result.optBoolean("truncated")
                        }
                    }
                    when {
                        matches.isNotEmpty() -> ""
                        result.optInt("receivedReplies") == 0 -> "No peers replied to this search. Try a track title."
                        else -> "No usable files came back for this search."
                    }
                }
            }

            LaunchedEffect(connected, busy, pendingQuery) {
                val submitted = pendingQuery
                if (connected && !busy && submitted != null) {
                    pendingQuery = null
                    intent.removeExtra(SEARCH_QUERY)
                    lastQuery = submitted
                    search(submitted)
                }
            }

            val fixtureFolder = (if (fixturePort in 1..65535) intent.getStringExtra(FIXTURE_FOLDER) else null)
                ?.takeIf { it.matches(Regex("EvannaProbe-[0-9a-f]{8}")) }
                ?.let { DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music/$it") }
            val chooseFolder = rememberSearchFolderPicker(fixtureFolder) { folder ->
                val selection = pendingTracks
                pendingTracks = null
                if (folder != null && selection != null && connected) download(selection, folder)
                else if (selection != null) message = "Choose a writable local music folder to download."
            }
            fun downloadToMusic(tracks: List<String>) {
                val folder = searchMusicFolder(applicationContext)
                if (folder == null) {
                    pendingTracks = tracks
                    chooseFolder()
                } else download(tracks, folder)
            }
            fun browse(file: JSONObject, albumOnly: Boolean) = run(if (albumOnly) "Opening album folder…" else "Browsing peer…") {
                val request = JSONObject().put("peer", file.getString("peer"))
                if (albumOnly) request.put("folder", file.folder())
                val result = checkNotNull(engine).request("browse", request)
                val rows = result.getJSONArray("files")
                val matches = (0 until rows.length()).map(rows::getJSONObject).distinctBy { it.getString("path") }
                val shown = if (albumOnly) matches
                    .filter(::canDownloadSoulseekTrack)
                    .sortedWith(compareBy(
                        { it.trackName().takeWhile(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE },
                        { it.trackName().lowercase(Locale.ROOT) },
                    )) else matches
                runOnUiThread {
                    if (!cancelRequested && !isDestroyed) {
                        if (albumOnly) {
                            albumFiles = shown
                            selected = shown.take(MAX_ALBUM_TRACKS).map { it.getString("path") }.toSet()
                        } else {
                            files = shown
                            searchResults = false
                            albumFiles = null
                        }
                    }
                }
                when {
                    !albumOnly -> "${shown.size} files from this peer."
                    shown.isEmpty() -> "No downloadable audio in this folder."
                    else -> "${counted(shown.size, "downloadable tracks")} in this folder."
                }
            }

            val terms = if (!searchOptions) query.trim() else listOf(artist, albumTitle, trackTitle).map { it.trim() }
                .filter(String::isNotEmpty).distinctBy { it.lowercase(Locale.ROOT) }
                .joinToString(" ").replace(QUERY_SPACES, " ")
            val canSearch = !busy && terms.length >= 2
            fun submitSearch() {
                if (canSearch) {
                    focus.clearFocus()
                    search(terms)
                }
            }
            val filteredFiles = remember(files, searchResults, format, freeSlotsOnly, resultFilter) {
                val keywords = resultFilter.trim().split(QUERY_SPACES).filter(String::isNotEmpty)
                if (!searchResults) files else files.filter { file ->
                    (!freeSlotsOnly || file.hasFreeSlot()) &&
                        (format == 0 || file.audioFormat() == if (format == 1) "FLAC" else "MP3") &&
                        keywords.all { file.getString("path").contains(it, ignoreCase = true) }
                }
            }
            val folders = remember(filteredFiles, showAlbums, searchResults) {
                if (!showAlbums || !searchResults) emptyList() else filteredFiles
                    .filter { it.folder().isNotEmpty() && canDownloadSoulseekTrack(it) }
                    .groupBy { it.getString("peer") to it.folder() }.values.toList()
            }
            val listingAlbums = searchResults && showAlbums
            val displayingResults = searchResults && files.isNotEmpty() && albumFiles == null && !busy
            val account = loginProfile.takeIf { connected } ?: remembered.takeUnless { downloads.running }
            val colors = EvannaDesign.colorScheme

            LazyColumn(Modifier.fillMaxSize().background(colors.background).systemBarsPadding().imePadding().padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 20.dp)) {
                item {
                    ScreenHeader("Soulseek", ::finish)
                    FlowRow(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { openDownloads() }) { Text("View downloads") }
                        TextButton(onClick = { settingsOpen = !settingsOpen }) {
                            Text(if (settingsOpen) "Hide settings" else "Settings")
                        }
                    }
                }
                if (settingsOpen) item {
                    SettingsSection {
                        if (connected) row { ActionRow("Music folder", enabled = !busy, onClick = chooseFolder) }
                        row {
                            SwitchRow("Allow metered downloads", checked = metered, enabled = !downloads.running) { value ->
                                metered = value
                                SoulseekDownloads.setAllowMetered(applicationContext, value)
                            }
                        }
                        if (account != null) row {
                            ActionRow("Sign out and forget", enabled = !busy && !adding, destructive = true) { signOut(account) }
                        }
                    }
                    Box(Modifier.size(12.dp))
                }
                if (!connected && downloads.running) item {
                    TextButton(onClick = {
                        val session = SoulseekDownloads.session.value
                        if (session != null) connect(session.login, save = false, fromStorage = false)
                    }, enabled = liveSession != null && !busy) { Text("Use active Soulseek session") }
                } else if (!connected) item {
                    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val saved = remembered
                        if (saved != null) {
                            Button(enabled = !busy && downloads.loaded, onClick = {
                                connect(saved, save = false, fromStorage = true)
                            }) { Text("Retry") }
                        } else {
                            Text("Sign in with an existing Soulseek account.", color = colors.onSurfaceVariant)
                            OutlinedTextField(username, { username = it.take(100) }, "Soulseek username", Modifier.fillMaxWidth())
                            OutlinedTextField(password, { password = it.take(256) }, "Soulseek password", Modifier.fillMaxWidth(), secret = true)
                            SwitchRow("Remember login on this device", checked = rememberLogin, enabled = !busy) { rememberLogin = it }
                            Button(enabled = accountLoaded && !busy && !downloads.running && downloads.loaded &&
                                username.isNotBlank() && password.isNotEmpty(), onClick = {
                                val profile = SoulseekLogin(username, password, fixturePort)
                                password = ""
                                connect(profile, save = rememberLogin, fromStorage = false)
                            }) { Text("Connect") }
                        }
                    }
                }
                if (connected) item {
                    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (searchOptions) {
                            OutlinedTextField(artist, { artist = it.take(MAX_QUERY_BYTES) }, "Artist name", Modifier.fillMaxWidth())
                            OutlinedTextField(albumTitle, { albumTitle = it.take(MAX_QUERY_BYTES) }, "Album title", Modifier.fillMaxWidth())
                            OutlinedTextField(trackTitle, { trackTitle = it.take(MAX_QUERY_BYTES) }, "Track title", Modifier.fillMaxWidth())
                        } else {
                            SearchField(query, { query = it.take(MAX_QUERY_BYTES); lastQuery = query },
                                "Artist, album or song", Modifier.fillMaxWidth(),
                                keyboardActions = KeyboardActions(onSearch = { submitSearch() }))
                        }
                        FlowRow {
                            Button(enabled = canSearch, onClick = ::submitSearch) { Text("Search peers") }
                            TextButton(onClick = {
                                focus.clearFocus()
                                searchOptions = !searchOptions
                            }) { Text(if (searchOptions) "Hide search options" else "Search options") }
                        }
                    }
                }
                if (connected && files.isNotEmpty() && downloads.unfinished && !downloads.running) item {
                    Text("New downloads wait behind the paused Soulseek batch.")
                    TextButton(onClick = { openDownloads(PeerSource.SOULSEEK) }) { Text("View paused download") }
                }
                albumFiles?.let { album ->
                    item {
                        Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${counted(selected.size, "tracks")} selected")
                            Button(enabled = !busy && !adding && selected.size in 1..MAX_ALBUM_TRACKS, onClick = {
                                downloadToMusic(album.filter { it.getString("path") in selected }.map(JSONObject::toString))
                            }) { Text(if (hasQueue) "Add album to queue" else "Download & Play album") }
                            TextButton(enabled = !busy, onClick = { albumFiles = null }) { Text("Back to search results") }
                        }
                    }
                }
                item {
                    val resultStatus = when {
                        busy -> busyText
                        !searchResults || albumFiles != null || files.isEmpty() -> message
                        filteredFiles.isEmpty() -> "No files match these filters."
                        listingAlbums && folders.isEmpty() -> "No downloadable album folders match."
                        listingAlbums -> counted(folders.size, "album folders")
                        else -> "${counted(filteredFiles.size, "files")} returned."
                    }
                    Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (displayingResults) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(resultStatus, style = EvannaDesign.typography.titleMedium,
                                    modifier = Modifier.weight(1f).semantics { heading() })
                                TextButton(onClick = {
                                    focus.clearFocus()
                                    filtersOpen = !filtersOpen
                                }) { Text(if (filtersOpen) "Hide filters" else "Filters") }
                            }
                            SingleChoiceSegmentedButtonRow(listOf("Tracks", "Albums"), if (showAlbums) 1 else 0,
                                { showAlbums = it == 1 }, Modifier.fillMaxWidth())
                            if (filtersOpen) SettingsSection {
                                row {
                                    SettingsCell {
                                        OutlinedTextField(resultFilter, { resultFilter = it.take(MAX_QUERY_BYTES) },
                                            "Filter files or folders", Modifier.fillMaxWidth())
                                    }
                                }
                                row {
                                    SettingsCell {
                                        SingleChoiceSegmentedButtonRow(listOf("Any format", "FLAC", "MP3"), format,
                                            { format = it }, Modifier.fillMaxWidth())
                                    }
                                }
                                row { SwitchRow("Open upload slots only", checked = freeSlotsOnly) { freeSlotsOnly = it } }
                            }
                        } else if (resultStatus.isNotEmpty()) {
                            Text(resultStatus, color = colors.onSurfaceVariant)
                        }
                        if (!busy && searchResults && albumFiles == null && limitedResults) {
                            Text("Search limit reached. Refine your terms for more specific results.",
                                style = RowNoteStyle, color = colors.onSurfaceVariant)
                        }
                        if (busy && !signingOut) TextButton(onClick = {
                            cancelAndClose()
                            connected = false
                            files = emptyList()
                            albumFiles = null
                            searchResults = false
                            message = "Session cancelled. Connect again to search."
                        }) { Text("Cancel") }
                    }
                }
                if (albumFiles == null && listingAlbums) itemsIndexed(folders, key = { _, tracks -> "folder:${tracks.first()}" }) { index, tracks ->
                    val file = tracks.first()
                    val folder = file.folder()
                    val formats = tracks.map { it.audioFormat() }.filter(String::isNotBlank).distinct().joinToString(" / ")
                    val details = listOf(file.getString("peer"), counted(tracks.size, "matching tracks"), formats)
                        .filter(String::isNotBlank).joinToString(" · ")
                    SoulseekResultGroup(index == 0, index == folders.lastIndex) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                .clickable(enabled = connected && !busy, role = Role.Button, onClickLabel = "Browse album") {
                                    browse(file, true)
                                }.padding(start = 14.dp, end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SoulseekResultText(folder.substringAfterLast('/'), details, Modifier.weight(1f))
                            Icon(PlayerIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                        }
                    }
                } else {
                    val results = albumFiles ?: filteredFiles
                    itemsIndexed(results, key = { _, file -> file.toString() }) { index, file ->
                        val title = file.trackName()
                        val size = Formatter.formatShortFileSize(this@SoulseekEngineActivity, file.getLong("size"))
                        SoulseekResultGroup(index == 0, index == results.lastIndex) {
                            if (albumFiles != null) {
                                val path = file.getString("path")
                                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 14.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    SoulseekResultText(title, size, Modifier.weight(1f))
                                    Switch(
                                        checked = path in selected,
                                        onCheckedChange = { include ->
                                            if (!include) selected = selected - path
                                            else if (selected.size < MAX_ALBUM_TRACKS) selected = selected + path
                                        },
                                        enabled = !busy && (path in selected || selected.size < MAX_ALBUM_TRACKS),
                                        modifier = Modifier.semantics { contentDescription = "Include $title" },
                                    )
                                }
                            } else {
                                val peer = file.getString("peer")
                                val details = if (searchResults) "$peer · $size · ${file.slotStatus()}" else "$peer · $size"
                                SoulseekTrackResult(
                                    title = title,
                                    details = details,
                                    folder = file.folder(),
                                    enabled = connected && !busy,
                                    downloadEnabled = !adding,
                                    queued = hasQueue,
                                    download = if (canDownloadSoulseekTrack(file)) ({ downloadToMusic(listOf(file.toString())) }) else null,
                                    browseAlbum = { browse(file, true) },
                                    browsePeer = { browse(file, false) },
                                )
                            }
                        }
                    }
                }
            }
        } }
    }

    private fun cancelAndClose() {
        cancelRequested = true
        engine?.cancelIfUnshared()
        worker.execute {
            engine?.close()
            engine = null
            loginProfile = null
        }
    }

    override fun onDestroy() {
        cancelAndClose()
        worker.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun SoulseekResultGroup(first: Boolean, last: Boolean, content: @Composable () -> Unit) {
    val top = if (first) 16.dp else 0.dp
    val bottom = if (last) 16.dp else 0.dp
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(top, top, bottom, bottom),
        color = EvannaDesign.colorScheme.surfaceContainer) {
        Column {
            content()
            if (!last) HorizontalDivider(Modifier.padding(start = 14.dp))
        }
    }
}

@Composable
private fun SoulseekResultText(title: String, details: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = EvannaDesign.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(details, style = RowNoteStyle, color = EvannaDesign.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SoulseekTrackResult(
    title: String, details: String, folder: String, enabled: Boolean, downloadEnabled: Boolean, queued: Boolean,
    download: (() -> Unit)?, browseAlbum: () -> Unit, browsePeer: () -> Unit,
) {
    val colors = EvannaDesign.colorScheme
    var options by remember { mutableStateOf(false) }
    val downloadLabel = if (queued) "Add to queue" else "Download & Play"
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        SoulseekResultText(title, details, Modifier.weight(1f).padding(end = 4.dp))
        if (download != null) {
            IconButton(onClick = download, enabled = enabled && downloadEnabled,
                colors = IconButtonDefaults.iconButtonColors(colors.primary)) {
                Box(Modifier.size(32.dp).background(colors.primary.copy(alpha = 0.10f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(if (queued) PlayerIcons.Plus else PlayerIcons.Play, "$downloadLabel $title", Modifier.size(15.dp))
                }
            }
        }
        Box {
            IconButton(onClick = { options = true }, enabled = enabled,
                colors = IconButtonDefaults.iconButtonColors(colors.onSurfaceVariant)) {
                Icon(PlayerIcons.More, "More options for $title", Modifier.size(20.dp))
            }
            DropdownMenu(options, onDismissRequest = { options = false }) {
                if (folder.isNotBlank()) MenuSectionTitle(folder)
                if (download != null) DropdownMenuItem(
                    text = { Text(downloadLabel) }, enabled = enabled && downloadEnabled,
                    icon = if (queued) PlayerIcons.Plus else PlayerIcons.Play,
                    onClick = { options = false; download() },
                )
                DropdownMenuItem(text = { Text("Browse album") }, enabled = enabled && folder.isNotBlank(),
                    onClick = { options = false; browseAlbum() })
                DropdownMenuItem(text = { Text("Browse peer") }, enabled = enabled,
                    onClick = { options = false; browsePeer() })
            }
        }
    }
}

internal fun JSONObject.trackName() = getString("path").replace('\\', '/').substringAfterLast('/')
private fun JSONObject.folder() = getString("path").replace('\\', '/').substringBeforeLast('/', "")
private fun JSONObject.audioFormat() = trackName().substringAfterLast('.', "").uppercase(Locale.ROOT)
private fun JSONObject.hasFreeSlot() = optInt("slots") > 0
private fun JSONObject.slotStatus() = if (hasFreeSlot()) "Open upload slot" else "No open upload slot"

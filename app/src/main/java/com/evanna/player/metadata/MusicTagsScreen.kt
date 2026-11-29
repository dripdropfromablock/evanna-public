package com.evanna.player.metadata

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evanna.player.ActionRow
import com.evanna.player.CheckRow
import com.evanna.player.EvannaDesign
import com.evanna.player.ScreenBackHandler
import com.evanna.player.ScreenHeader
import com.evanna.player.SettingsCell
import com.evanna.player.SettingsLink
import com.evanna.player.SettingsSection
import com.evanna.player.SwitchRow
import com.evanna.player.library.LibraryFilter
import com.evanna.player.library.LibraryGroupKind
import com.evanna.player.library.LocalLibrary
import com.evanna.player.library.isLocalTree
import com.evanna.player.ui.OutlinedTextField
import com.evanna.player.ui.SearchField
import com.evanna.player.ui.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class TagsPage {
    HOME, MISSING, MISSING_TRACKS, FILE_STATUS, AUDIT_FIELDS, SCOPE, BULK, EDIT_FIELD, ONLINE, PREVIEW, LYRICS, EDITOR, EDIT_VALUE
}

@Composable
internal fun MusicTagsScreen(onBack: () -> Unit, bottomInset: Dp, target: TagEditTarget? = null) {
    val context = LocalContext.current.applicationContext
    var pages by rememberSaveable(target) { mutableStateOf(arrayListOf(if (target == null) TagsPage.HOME else TagsPage.EDITOR)) }
    val page = pages.last()
    val pageState = rememberSaveableStateHolder()
    var scope by rememberSaveable { mutableStateOf<TagScope?>(null) }
    var scopeType by rememberSaveable { mutableStateOf(TagScopeKind.ALBUM) }
    var scopeSearch by rememberSaveable { mutableStateOf("") }
    var auditFields by rememberSaveable { mutableStateOf(ArrayList(MusicTagField.entries.filter { it.defaultAudit })) }
    var missingField by rememberSaveable { mutableStateOf(MusicTagField.TITLE) }
    var embeddedOnly by rememberSaveable { mutableStateOf(false) }
    var fileStatus by rememberSaveable { mutableStateOf(TagFileStatus.UNAVAILABLE) }
    var onlyMissing by rememberSaveable { mutableStateOf<MusicTagField?>(null) }
    var excluded by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var editField by rememberSaveable { mutableStateOf(MusicTagField.GENRE) }
    var newValue by rememberSaveable { mutableStateOf("") }
    var drafts by rememberSaveable(target) { mutableStateOf(HashMap<MusicTagField, TagChange>()) }
    var fillMissing by rememberSaveable { mutableStateOf(true) }
    var clearValue by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var progress by remember { mutableStateOf("Checking music files…") }
    var sources by remember { mutableStateOf<List<MusicTagSource>?>(null) }
    var indexFailed by remember { mutableStateOf(false) }
    var inspected by remember { mutableStateOf(emptyMap<String, TagAuditEntry>()) }
    var auditComplete by remember { mutableStateOf(false) }
    var inspection by remember { mutableStateOf<Job?>(null) }
    var inspectionMessage by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var stopSaving by remember { mutableStateOf(false) }
    var pendingRoot by rememberSaveable { mutableStateOf<String?>(null) }
    var grantRevision by remember { mutableIntStateOf(0) }
    var grantMessage by remember { mutableStateOf<String?>(null) }
    val saveResults = remember { mutableStateMapOf<String, TagSaveResult>() }
    val copyResults = remember { mutableStateMapOf<String, TagSaveResult>() }
    var pendingCopies by remember { mutableStateOf(emptyList<TagFilePreview>()) }
    var review by remember { mutableStateOf<ReviewedTagEdits?>(null) }
    var lookup by remember { mutableStateOf(OnlineTagLookupState("")) }
    var lookupSelection by remember { mutableStateOf(emptyList<TagAuditEntry>()) }
    val revision = LocalLibrary.scansFinished
    val jobs = rememberCoroutineScope()
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        val requested = pendingRoot
        pendingRoot = null
        if (folder != null && requested != null) {
            grantMessage = if (folder.toString() != requested || !isLocalTree(context, folder)) {
                "Select the same folder shown in Music Folders."
            } else {
                try {
                    context.contentResolver.takePersistableUriPermission(folder,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    if (context.canWriteTags(folder)) null else "Android granted read access only."
                } catch (_: SecurityException) {
                    "Android could not grant write access to this folder."
                }
            }
            grantRevision++
        }
    }

    val copyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        val batch = pendingCopies
        pendingCopies = emptyList()
        if (folder != null && batch.isNotEmpty() && !saving) {
            saving = true
            stopSaving = false
            jobs.launch {
                var copied = false
                try {
                    for (file in batch) {
                        if (stopSaving) break
                        val result = try {
                            val name = saveTaggedMusicCopy(context, folder, file)
                            copied = true
                            TagSaveResult(true, "Copied · $name")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: SecurityException) {
                            TagSaveResult(false, "Write access is required for the copy folder.")
                        } catch (failure: Exception) {
                            val message = when (failure.message) {
                                "SOURCE_CHANGED" -> "The source changed since review. Open the editor again."
                                "NO_COPY_CHANGES" -> "The embedded tags already match."
                                else -> "Could not save a verified tagged copy."
                            }
                            TagSaveResult(false, message)
                        }
                        copyResults[file.source.id] = result
                    }
                } finally {
                    saving = false
                    if (copied) LocalLibrary.refreshIndexedFolder(context, folder)
                }
            }
        }
    }

    fun save(batch: List<TagFilePreview>, origin: TagOrigin?) {
        if (saving || batch.isEmpty()) return
        saving = true
        stopSaving = false
        jobs.launch {
            val updatedRoots = mutableSetOf<String>()
            val updatedIds = mutableSetOf<String>()
            try {
                for (file in batch) {
                    if (stopSaving) break
                    val result = try {
                        val name = saveTagSidecar(context, file, origin)
                        updatedRoots += file.source.root
                        updatedIds += file.source.id
                        TagSaveResult(true, "Saved · $name")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: SecurityException) {
                        TagSaveResult(false, "Write access is required for this music folder.")
                    } catch (failure: Exception) {
                        val message = when (failure.message) {
                            "SOURCE_CHANGED" -> "The tags changed since review. Refresh and review them again."
                            "INVALID_SIDECAR" -> "The existing tag file could not be read."
                            else -> "Could not save tags beside this file."
                        }
                        TagSaveResult(false, message)
                    }
                    saveResults[file.source.id] = result
                }
            } finally {
                saving = false
                grantRevision++
                LocalLibrary.refreshTaggedFiles(context, updatedRoots, updatedIds)
            }
        }
    }

    fun inspect(targets: List<MusicTagSource>, fullScan: Boolean = false, onRead: (List<TagAuditEntry>) -> Unit = {}) {
        if (inspection != null) return
        val unread = if (fullScan) targets else targets.filter { source ->
            val entry = inspected[source.id]
            entry == null || (entry.values != null && !entry.sidecarIssue && entry.snapshot == null)
        }
        inspectionMessage = null
        if (unread.isEmpty()) {
            if (fullScan) auditComplete = true
            onRead(targets.mapNotNull { inspected[it.id] })
            return
        }
        val requestingPage = pages.last()
        progress = "Checking music files…"
        inspection = jobs.launch {
            try {
                val result = auditMusicTags(context, unread, captureSnapshot = !fullScan) { checked, total ->
                    withContext(Dispatchers.Main.immediate) { progress = "Checking music files · $checked of $total" }
                }
                val read = result.associateBy { it.source.id }
                inspected = if (fullScan) read else inspected + read
                if (fullScan) auditComplete = true
                if (pages.last() == requestingPage) onRead(targets.mapNotNull { inspected[it.id] })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                inspectionMessage = "Music tags could not be checked. Try again."
            } finally {
                inspection = null
            }
        }
    }

    LaunchedEffect(context, revision, refresh, target) {
        inspection?.cancelAndJoin()
        auditComplete = false
        inspected = emptyMap()
        indexFailed = false
        try {
            sources = withContext(Dispatchers.IO) {
                val filter = target?.album?.filter() ?: LibraryFilter()
                LocalLibrary.database(context).musicTagSources(filter, target?.songId)
            }
            if (target != null) inspect(sources.orEmpty())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            indexFailed = true
        }
    }

    fun open(destination: TagsPage) { pages = ArrayList(pages + destination) }
    fun back() {
        if (saving) return
        inspection?.cancel()
        inspectionMessage = null
        if (page == TagsPage.PREVIEW) copyResults.clear()
        if (page == TagsPage.ONLINE) {
            lookup = OnlineTagLookupState("")
            lookupSelection = emptyList()
        }
        if (pages.size > 1) pages = ArrayList(pages.dropLast(1)) else onBack()
    }
    fun openLookup(selection: List<TagAuditEntry>, artist: String?) {
        lookupSelection = selection.filter { it.values != null && !it.sidecarIssue }
        if (lookupSelection.isEmpty()) {
            inspectionMessage = "No readable music files in this selection."
            return
        }
        val album = lookupSelection.mapNotNull { it.values?.get(MusicTagField.ALBUM) }.distinct().singleOrNull()
        val release = artist ?: album
        val query = release ?: lookupSelection.singleOrNull()?.source?.title.orEmpty()
        lookup = OnlineTagLookupState(query.take(240), byTrack = release == null && lookupSelection.size == 1)
        open(TagsPage.ONLINE)
    }

    fun startBulk(field: MusicTagField?) {
        onlyMissing = field
        excluded = arrayListOf()
        editField = field?.takeUnless { it == MusicTagField.ARTWORK } ?: MusicTagField.GENRE
        newValue = ""
        fillMissing = true
        clearValue = false
        open(TagsPage.BULK)
    }

    ScreenBackHandler(pages.size > 1, ::back)
    if (page == TagsPage.LYRICS) {
        BulkLyricsScreen(bottomInset, ::back)
        return
    }
    val index = sources.orEmpty()
    val allEntries = remember(index, inspected) {
        index.map { inspected[it.id] ?: TagAuditEntry(it, null) }
    }
    val scoped = remember(allEntries, scope) { allEntries.filter { scope?.includes(it.source) != false } }
    val missing = remember(scoped, missingField, embeddedOnly) { scoped.filter { it.isMissing(missingField, embeddedOnly) } }
    val bulk = remember(scoped, onlyMissing, embeddedOnly) {
        onlyMissing?.let { field -> scoped.filter { it.isMissing(field, embeddedOnly) } } ?: scoped
    }
    val editable = remember(bulk, inspected) {
        bulk.filter { it.source.status == TagFileStatus.READABLE && !it.sidecarIssue &&
            (it.values != null || it.source.id !in inspected) }.mapTo(HashSet()) { it.source.id }
    }
    val selected = remember(bulk, editable, excluded) {
        val unchecked = excluded.toHashSet()
        bulk.filter { it.source.id in editable && it.source.id !in unchecked }
    }
    val values = remember(selected, editField) { selected.map { it.values?.get(editField) }.distinct() }
    val change = when {
        clearValue && !fillMissing -> TagChange.Clear
        editField.accepts(newValue.trim()) -> TagChange.Set(newValue.trim())
        else -> null
    }
    val scopeTitle = scope?.let { group ->
        allEntries.firstOrNull { group.includes(it.source) }?.source?.let { scopeLabel(group, it) } ?: group.kind.label
    } ?: "All music"
    if (page == TagsPage.ONLINE) {
        OnlineTagLookup(lookup, lookupSelection, bottomInset, ::back) { preview, origin, edition, unmatched ->
            saveResults.clear()
            grantMessage = null
            review = ReviewedTagEdits(preview, lookupSelection.size, origin, edition, unmatched)
            open(TagsPage.PREVIEW)
        }
        return
    }
    val writeGrants = if (page == TagsPage.PREVIEW) remember(grantRevision) {
        context.contentResolver.persistedUriPermissions.filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri.toString() }.toSet()
    } else emptySet()
    val title = when (page) {
        TagsPage.HOME -> "Music Tags"
        TagsPage.EDITOR -> "Edit tags"
        TagsPage.EDIT_VALUE -> editField.label
        TagsPage.MISSING -> "Missing Tags"
        TagsPage.MISSING_TRACKS -> "Missing ${missingField.label.lowercase()}"
        TagsPage.FILE_STATUS -> fileStatus.label
        TagsPage.AUDIT_FIELDS -> "Tags to check"
        TagsPage.SCOPE -> "Choose tracks"
        TagsPage.BULK -> "Bulk Edit"
        TagsPage.EDIT_FIELD -> "Choose tag"
        TagsPage.ONLINE -> "Online tag lookup"
        TagsPage.PREVIEW -> "Review changes"
        TagsPage.LYRICS -> "Find missing lyrics"
    }

    val rows: LazyListScope.() -> Unit = {
        item { ScreenHeader(title, ::back) }
        if (sources == null || indexFailed || inspection != null || inspectionMessage != null) item {
            SettingsSection {
                if (indexFailed) {
                    row { SettingsCell { Text("Music tags could not be loaded from the library.") } }
                    row { ActionRow("Try again") { refresh++ } }
                } else if (sources == null) row { SettingsCell { Text("Loading library…") } }
                if (inspection != null) {
                    row { SettingsCell { Text(progress) } }
                    row { ActionRow("Cancel check") { inspection?.cancel() } }
                }
                inspectionMessage?.let { message -> row { SettingsCell { Text(message) } } }
            }
        }
        when (page) {
            TagsPage.EDITOR -> item {
                SettingsSection(target?.album?.title ?: allEntries.singleOrNull()?.source?.title) {
                    if (sources != null && inspection == null && selected.isEmpty()) {
                        row { SettingsCell { Text("No readable music files in this selection.") } }
                    }
                    for (field in editorFields) row(field) {
                        val stored = selected.map { it.values?.get(field) }.distinct()
                        val current = when {
                            stored.size > 1 -> "Mixed values"
                            else -> stored.singleOrNull() ?: "Missing"
                        }
                        val draft = when (val change = drafts[field]) {
                            is TagChange.Set -> change.value
                            TagChange.Clear -> "Clear"
                            TagChange.UseEmbedded -> "Use embedded value"
                            null -> null
                        }
                        SettingsLink(field.label, draft?.let { "Current · $current\nNew · $it" } ?: current) {
                            if (inspection == null && selected.isNotEmpty()) {
                                editField = field
                                newValue = (drafts[field] as? TagChange.Set)?.value
                                    ?: if (drafts[field] == null) stored.singleOrNull().orEmpty() else ""
                                open(TagsPage.EDIT_VALUE)
                            }
                        }
                    }
                    row { ActionRow("Review changes", enabled = drafts.isNotEmpty() && inspection == null) {
                        inspect(selected.map { it.source }) { read ->
                            saveResults.clear()
                            grantMessage = null
                            review = ReviewedTagEdits(previewTagEdits(read, drafts, fillMissing = false), index.size)
                            open(TagsPage.PREVIEW)
                        }
                    } }
                    row { ActionRow("Look up tags online", enabled = selected.isNotEmpty() && inspection == null) {
                        inspect(selected.map { it.source }) { openLookup(it, null) }
                    } }
                }
            }
            TagsPage.EDIT_VALUE -> item {
                OutlinedTextField(newValue, { newValue = it.take(512) }, editField.label,
                    modifier = Modifier.fillMaxWidth(),
                    isError = newValue.isNotBlank() && !editField.accepts(newValue.trim()))
                SettingsSection {
                    row { ActionRow("Use this value", enabled = editField.accepts(newValue.trim())) {
                        drafts = HashMap(drafts).apply { put(editField, TagChange.Set(newValue.trim())) }
                        back()
                    } }
                    row { ActionRow("Clear this field") {
                        drafts = HashMap(drafts).apply { put(editField, TagChange.Clear) }
                        back()
                    } }
                    if (selected.any { editField in it.overridden }) row { ActionRow("Use embedded value") {
                        drafts = HashMap(drafts).apply { put(editField, TagChange.UseEmbedded) }
                        back()
                    } }
                    if (editField in drafts) row { ActionRow("Remove pending change") {
                        drafts = HashMap(drafts).apply { remove(editField) }
                        back()
                    } }
                }
            }
            TagsPage.HOME -> item {
                SettingsSection {
                    row { SettingsLink("Find missing tags", "Find blank tags and missing covers") {
                        open(TagsPage.MISSING)
                        if (sources != null && !auditComplete) inspect(index, fullScan = true)
                    } }
                    row { SettingsLink("Bulk Edit", "Review changes across albums, artists, or selected tracks") { startBulk(null) } }
                    row { SettingsLink("Find missing lyrics", "Fill missing lyrics by album, artist, or library") { open(TagsPage.LYRICS) } }
                }
            }
            TagsPage.MISSING -> {
                item {
                    SettingsSection {
                        row { SettingsLink("Scope", value = scopeTitle) { open(TagsPage.SCOPE) } }
                        row { SettingsLink("Tags to check", value = auditFields.size.toString()) { open(TagsPage.AUDIT_FIELDS) } }
                        row { SwitchRow("Check embedded tags only", checked = embeddedOnly) { embeddedOnly = it } }
                        row { ActionRow(if (auditComplete) "Refresh audit" else "Scan music files",
                            enabled = sources != null && inspection == null) { inspect(index, fullScan = true) } }
                    }
                }
                if (auditComplete) item {
                    SettingsSection("Missing tags") {
                        for (field in MusicTagField.entries.filter { it in auditFields }) row(field) {
                            SettingsLink(field.label, value = scoped.count { it.isMissing(field, embeddedOnly) }.toString()) {
                                missingField = field
                                open(TagsPage.MISSING_TRACKS)
                            }
                        }
                        if (auditFields.isEmpty()) row { SettingsCell { Text("Choose tags to check.") } }
                    }
                }
                val sidecarIssues = scoped.count { it.sidecarIssue }
                if (sidecarIssues > 0) item {
                    SettingsSection { row { SettingsCell { Text("$sidecarIssues tracks have unreadable tag files.") } } }
                }
                val fileStatuses = scoped.groupingBy { it.source.status }.eachCount().filterKeys { it != TagFileStatus.READABLE }
                if (fileStatuses.isNotEmpty()) item {
                    SettingsSection("File status") {
                        for ((status, count) in fileStatuses) row(status) {
                            SettingsLink(status.label, value = count.toString()) { fileStatus = status; open(TagsPage.FILE_STATUS) }
                        }
                    }
                }
            }
            TagsPage.MISSING_TRACKS -> {
                if (auditComplete) item {
                    SettingsSection {
                        row { SettingsCell { Text("${missing.size} tracks in $scopeTitle") } }
                        if (missingField != MusicTagField.ARTWORK && missing.isNotEmpty()) row {
                            ActionRow("Bulk Edit these tracks") { startBulk(missingField) }
                        }
                    }
                }
                items(missing, key = { it.source.id }) { TrackAuditRow(it.source) }
            }
            TagsPage.FILE_STATUS -> items(scoped.filter { it.source.status == fileStatus }, key = { it.source.id }) {
                TrackAuditRow(it.source)
            }
            TagsPage.AUDIT_FIELDS -> item {
                SettingsSection {
                    for (field in MusicTagField.entries) row(field) {
                        SwitchRow(field.label, checked = field in auditFields) { checked ->
                            auditFields = ArrayList(if (checked) auditFields + field else auditFields - field)
                        }
                    }
                }
            }
            TagsPage.SCOPE -> tagScopePicker(index, scopeType, scopeSearch,
                { scopeType = it; scopeSearch = "" }, { scopeSearch = it }, includeTrack = true) { group ->
                scope = group
                excluded = arrayListOf()
                back()
                if (pages.last() == TagsPage.BULK && group != null) inspect(index.filter(group::includes))
            }
            TagsPage.BULK -> {
                item {
                    SettingsSection {
                        row { SettingsLink("Scope", value = scopeTitle) { open(TagsPage.SCOPE) } }
                        if (onlyMissing != null) row {
                            SettingsCell { Text("Only tracks missing ${onlyMissing?.label?.lowercase()}") }
                        }
                        row { SettingsLink("Tag", value = editField.label) { open(TagsPage.EDIT_FIELD) } }
                        row { CheckRow("Fill missing only", selected = fillMissing) { fillMissing = true; clearValue = false } }
                        row { CheckRow("Replace existing", selected = !fillMissing) { fillMissing = false } }
                        if (!fillMissing) row { SwitchRow("Clear this tag", checked = clearValue) { clearValue = it } }
                    }
                }
                if (!clearValue) item {
                    OutlinedTextField(newValue, { newValue = it.take(512) }, "New ${editField.label.lowercase()}",
                        modifier = Modifier.fillMaxWidth(), isError = newValue.isNotBlank() && !editField.accepts(newValue.trim()))
                }
                item {
                    val summary = when {
                        values.isEmpty() -> "Unreviewed"
                        values.size > 1 -> "Mixed values"
                        else -> values.single() ?: "Missing"
                    }
                    SettingsSection("${selected.size} tracks selected", footer = "Current ${editField.label.lowercase()} · $summary") {
                        row { ActionRow("Preview changes", enabled = change != null && selected.isNotEmpty() && inspection == null) {
                            if (change != null) {
                                val edits = mapOf(editField to change)
                                val fill = fillMissing
                                inspect(selected.map { it.source }) { reviewed ->
                                    saveResults.clear()
                                    grantMessage = null
                                    review = ReviewedTagEdits(previewTagEdits(reviewed, edits, fill), bulk.size)
                                    open(TagsPage.PREVIEW)
                                }
                            }
                        } }
                        row { ActionRow("Look up tags online", enabled = selected.isNotEmpty() && inspection == null) {
                            val artist = scope?.takeIf { it.kind == TagScopeKind.ARTIST || it.kind == TagScopeKind.ALBUM_ARTIST }?.value
                            inspect(selected.map { it.source }) { openLookup(it, artist) }
                        } }
                    }
                }
                items(bulk, key = { it.source.id }) { entry ->
                    SettingsSection { row {
                        val canEdit = entry.source.id in editable
                        SwitchRow(entry.source.title, note = if (entry.sidecarIssue) "Tag file could not be read" else trackSubtitle(entry.source),
                            checked = canEdit && entry.source.id !in excluded, enabled = canEdit && inspection == null) { checked ->
                            excluded = ArrayList(if (checked) excluded - entry.source.id else excluded + entry.source.id)
                        }
                    } }
                }
            }
            TagsPage.EDIT_FIELD -> item {
                SettingsSection {
                    for (field in MusicTagField.entries.filter { it != MusicTagField.ARTWORK }) row(field) {
                        CheckRow(field.label, selected = field == editField) { editField = field; newValue = ""; back() }
                    }
                }
            }
            TagsPage.PREVIEW -> {
                val preview = review?.files.orEmpty()
                val remaining = preview.filter { saveResults[it.source.id]?.saved != true }
                val writable = remaining.filter { it.source.root in writeGrants }
                val readOnly = remaining.filterNot { it.source.root in writeGrants }.distinctBy { it.source.root }
                val copies = preview.filter { it.copyFormat() != null && copyResults[it.source.id]?.saved != true }
                item {
                    SettingsSection(footer = if (preview.isNotEmpty()) "Tags are saved in a JSON file beside each song." else null) {
                        row { SettingsCell {
                            Text(review?.let { "${preview.size} files would change · ${it.reviewed - preview.size} skipped" }
                                ?: "Return to Bulk Edit to review the current tags.")
                            review?.origin?.let { Text("Source · ${it.provider.label}") }
                            review?.edition?.let { Text("Edition · $it") }
                            review?.unmatched?.takeIf { it > 0 }?.let { Text("$it unmatched or conflicting") }
                        } }
                        grantMessage?.let { message -> row { SettingsCell { Text(message) } } }
                        if (saveResults.isNotEmpty()) row { SettingsCell {
                            val saved = saveResults.values.count { it.saved }
                            Text("$saved saved · ${saveResults.size - saved} failed")
                        } }
                        if (saving) row {
                            ActionRow("Stop after this file", enabled = !stopSaving) { stopSaving = true }
                        } else {
                            if (writable.isNotEmpty()) row {
                                ActionRow("Save beside songs") { save(writable, review?.origin) }
                            }
                            if (copies.isNotEmpty()) row {
                                val format = copies.mapNotNull { it.copyFormat() }.distinct().singleOrNull()?.name
                                val description = format?.let { "$it " }.orEmpty()
                                val label = "Save tagged $description${if (copies.size == 1) "copy" else "copies"}"
                                ActionRow(label) {
                                    pendingCopies = copies
                                    copyPicker.launch(null)
                                }
                            }
                            for (file in readOnly) row(file.source.root) {
                                ActionRow("Allow writes to ${file.source.folder}") {
                                    pendingRoot = file.source.root
                                    grantMessage = null
                                    folderPicker.launch(Uri.parse(file.source.root))
                                }
                            }
                        }
                    }
                }
                items(preview, key = { it.source.id }) { file ->
                    SettingsSection {
                        row { SettingsCell {
                            Text(file.source.title, style = EvannaDesign.typography.titleSmall)
                            Text(trackSubtitle(file.source))
                            for (edit in file.changes) {
                                Text(edit.field.label, style = EvannaDesign.typography.labelLarge)
                                Text("Current · ${edit.before ?: "Missing"}")
                                val result = when {
                                    edit.useEmbedded -> "Use embedded value · ${edit.after ?: "Missing"}"
                                    edit.after == null -> "Clear this tag"
                                    else -> edit.after
                                }
                                Text("New · $result")
                            }
                            saveResults[file.source.id]?.let { Text(it.message) }
                            copyResults[file.source.id]?.let { Text(it.message) }
                        } }
                    }
                }
            }
            TagsPage.ONLINE, TagsPage.LYRICS -> Unit
        }
    }
    pageState.SaveableStateProvider(page.name) {
        LazyColumn(state = rememberLazyListState(), modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp + bottomInset),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = rows)
    }
}

private val editorFields = listOf(MusicTagField.TITLE, MusicTagField.ARTIST, MusicTagField.ALBUM, MusicTagField.ALBUM_ARTIST,
    MusicTagField.TRACK_NUMBER, MusicTagField.DISC_NUMBER, MusicTagField.YEAR, MusicTagField.GENRE)

private data class TagSaveResult(val saved: Boolean, val message: String)
private data class ReviewedTagEdits(
    val files: List<TagFilePreview>,
    val reviewed: Int,
    val origin: TagOrigin? = null,
    val edition: String? = null,
    val unmatched: Int = 0,
)

internal fun LazyListScope.tagScopePicker(
    sources: List<MusicTagSource>,
    kind: TagScopeKind,
    search: String,
    onKindChange: (TagScopeKind) -> Unit,
    onSearchChange: (String) -> Unit,
    includeTrack: Boolean = false,
    onSelect: (TagScope?) -> Unit,
) {
    item {
        SettingsSection {
            row { ActionRow("All music") { onSelect(null) } }
            val kinds = if (includeTrack) TagScopeKind.entries else TagScopeKind.entries - TagScopeKind.TRACK
            for (option in kinds) row(option) {
                CheckRow(option.label, selected = kind == option) { onKindChange(option) }
            }
        }
    }
    item { SearchField(search, { onSearchChange(it.take(120)) }, "Find ${kind.label.lowercase()}") }
    val groups = sources.groupBy(kind::scopeOf)
        .map { (group, tracks) -> Triple(group, scopeLabel(group, tracks.first()), tracks.size) }
        .filter { it.second.contains(search.trim(), ignoreCase = true) }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.second })
    items(groups, key = { it.first }) { (group, label, count) ->
        SettingsSection { row { SettingsLink(label, value = "$count tracks") { onSelect(group) } } }
    }
}

internal fun scopeLabel(scope: TagScope, source: MusicTagSource): String = when (scope.kind) {
    TagScopeKind.ALBUM -> listOfNotNull(scope.value ?: "Unknown album", scope.qualifier).joinToString(" · ")
    TagScopeKind.FOLDER -> source.folder
    TagScopeKind.TRACK -> listOfNotNull(source.title, source.artist, source.filename).distinct().joinToString(" · ")
    else -> scope.value ?: "Unknown ${scope.kind.label.lowercase()}"
}

private fun trackSubtitle(source: MusicTagSource): String = listOfNotNull(source.artist, source.album, source.folder, source.filename,
    source.status.label.takeUnless { source.status == TagFileStatus.READABLE }).joinToString(" · ")

@Composable
private fun TrackAuditRow(source: MusicTagSource) {
    SettingsSection { row { SettingsCell {
        Text(source.title, style = EvannaDesign.typography.titleSmall)
        Text(trackSubtitle(source), color = EvannaDesign.colorScheme.onSurfaceVariant)
    } } }
}

package com.evanna.player.webmusic

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.evanna.player.library.isLocalTree
import com.evanna.player.network.CancelScope
import java.io.IOException

internal enum class PeerInterruption(val detail: String) {
    OFFLINE("Network connection lost. Reconnect, then resume."),
    METERED("This transfer is paused on a metered network. Switch to unmetered Wi-Fi or allow metered data for this attempt."),
    FOLDER("The music folder is unavailable. Choose a writable folder for the remaining tracks."),
    PEER("The peer did not finish sending this track. Resume to try again."),
    ACCOUNT("Sign in with the Soulseek account that added these tracks to resume."),
}

internal class PeerDownloadInterrupted(val reason: PeerInterruption) : IOException(reason.detail)

// Only the in-process loopback fixtures can replace the network check.
@Volatile internal var peerFixtureNetwork: PeerInterruption? = null

internal fun peerNetworkInterruption(context: Context, metered: Boolean, fixture: Boolean): PeerInterruption? {
    if (fixture) return peerFixtureNetwork?.takeUnless { metered && it == PeerInterruption.METERED }
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val network = manager?.activeNetwork?.let(manager::getNetworkCapabilities) ?: return PeerInterruption.OFFLINE
    return PeerInterruption.METERED.takeIf { !metered && !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
}

internal fun checkPeerNetwork(context: Context, metered: Boolean, fixture: Boolean) {
    peerNetworkInterruption(context, metered, fixture)?.let { throw PeerDownloadInterrupted(it) }
}

internal fun peerFolderAvailable(context: Context, folder: Uri): Boolean = runCatching {
    val resolver = context.contentResolver
    if (!isLocalTree(context, folder) || resolver.persistedUriPermissions.none {
            it.uri == folder && it.isReadPermission && it.isWritePermission
        }) return false
    val document = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
    resolver.query(document, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use {
        it.moveToFirst() && (it.getInt(0) and Document.FLAG_DIR_SUPPORTS_CREATE) != 0
    } == true
}.getOrDefault(false)

internal fun checkPeerFolder(context: Context, folder: Uri) {
    if (!peerFolderAvailable(context, folder)) throw PeerDownloadInterrupted(PeerInterruption.FOLDER)
}

internal fun savePeerTrack(context: Context, folder: Uri, audio: StagedWebAudio, cancel: CancelScope): Uri {
    checkPeerFolder(context, folder)
    try {
        return WebMusicImport.saveSearchTrack(context, folder, audio, cancel)
    } catch (failure: Exception) {
        cancel.checkActive()
        if (failure is SecurityException) throw PeerDownloadInterrupted(PeerInterruption.FOLDER)
        checkPeerFolder(context, folder)
        throw failure
    }
}

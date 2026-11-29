package com.evanna.player.playback

import android.app.Instrumentation
import android.content.Intent
import android.media.AudioDeviceInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.evanna.player.MainActivity
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer

@UnstableApi
internal object MixerRouteUiProbe {
    fun run(instrumentation: Instrumentation): String {
        val context = instrumentation.targetContext
        check(context.packageName == "com.evanna.player.sourcesqa")
        val mismatched = MixerSink(preferredMixerDeviceId = 9)
        val connected = MixerSink(preferredMixerDeviceId = 3)
        val starts = ArrayDeque(listOf(mismatched, connected))
        val owner = UsbSessionOwner(UsbPlaybackController(openAndroidOutput = { bitPerfect ->
            check(bitPerfect)
            AndroidAudioOutput({ _, _ -> starts.removeFirst() }, bitPerfect = true)
        }) { error("Direct USB is outside this fixture") }, object : PlaybackFocus {
            override var held = false
            override fun request(): Boolean { held = true; return true }
            override fun abandon() { held = false }
        })
        val driver = PlayerUiProbe.Driver(instrumentation)
        val routeMessage = "The audio output changed. Press Play to try again or choose an output."
        fun awaitFailure(label: String, sink: MixerSink) {
            driver.await("$label failed to clear the preference and stop playback") {
                owner.snapshot.value.failure == UsbPlaybackFailure.ROUTE_CHANGED && !sink.preferenceActive
            }
            driver.await("$label did not display the recovery message") { driver.visible(routeMessage) }
            check(owner.snapshot.value.route == PlaybackRoute.ANDROID)
        }

        var activity: MainActivity? = null
        var player: EvannaPlayer? = null
        var session: MediaSession? = null
        try {
            runBlocking {
                check(owner.openAndroid(bitPerfect = true))
                check(owner.replaceQueue(PlayerUiProbe.source("Mixer route fixture")))
            }
            val queueId = checkNotNull(owner.queue.value.current).id
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            instrumentation.runOnMainSync {
                player = EvannaPlayer(owner)
                session = MediaSession.Builder(context, checkNotNull(player)).setId("mixer-route-ui").build()
                activity.connectPlayback(checkNotNull(session).token)
            }
            driver.clickDescription("Open Now Playing")
            driver.clickDescription("Play playback")
            awaitFailure("Startup mismatch", mismatched)
            check(mismatched.framesWritten == 0)
            check(owner.queue.value.current?.id == queueId)

            runBlocking { check(owner.openAndroid(bitPerfect = true)) }
            driver.clickDescription("Play playback")
            driver.await("Matched route did not play") {
                owner.snapshot.value.androidStream?.bitPerfect == true && connected.framesWritten > 0
            }
            val framesAtLoss = connected.disconnect()
            check(framesAtLoss > 0)
            awaitFailure("Mid-track route loss", connected)
            check(connected.framesWritten == framesAtLoss)
            check(owner.queue.value.current?.id == queueId)
            return "Now Playing rejected a simulated startup mismatch after 0 frames, then stopped at $framesAtLoss frames " +
                "on simulated mid-track route loss. Both cleared the fixture preference, kept the queue and showed retry guidance."
        } finally {
            instrumentation.runOnMainSync { activity?.finish(); session?.release(); player?.release() }
            runBlocking { owner.close() }
        }
    }

    private class MixerSink(override val preferredMixerDeviceId: Int) : AndroidTrackSink {
        override val sampleRate = 48000
        override val channels = 2
        override val primingFrames = 0
        override val deviceId = 3
        override val deviceType = AudioDeviceInfo.TYPE_USB_HEADSET
        override val bitPerfect = true
        override val encodingBits = 16
        override val underruns = 0
        override val playbackHead get() = framesWritten
        @Volatile override var routeChanged = false
            private set
        @Volatile var framesWritten = 0
            private set
        @Volatile var preferenceActive = false
            private set

        override fun play() { preferenceActive = true }
        override fun ready() = preferenceActive && !routeChanged
        override fun write(data: FloatArray, offset: Int, count: Int): Int = error("Expected integer PCM")
        override fun writePcm(data: ByteBuffer, offset: Int, count: Int): Int {
            Thread.sleep(8)
            return synchronized(this) {
                if (routeChanged) return@synchronized -1
                framesWritten += count / channels
                count
            }
        }
        @Synchronized fun disconnect(): Int {
            routeChanged = true
            return framesWritten
        }
        override fun pauseAndFlush() = Unit
        override fun clearMixerPreference() { preferenceActive = false }
        override fun release() = Unit
    }
}

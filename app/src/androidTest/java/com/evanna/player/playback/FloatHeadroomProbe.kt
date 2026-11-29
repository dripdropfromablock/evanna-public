package com.evanna.player.playback

import android.app.Instrumentation
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import com.evanna.player.decoder.DecodedAudioTrack
import com.evanna.player.decoder.NativeDecoder
import com.evanna.player.equalizer.SoundConfig
import com.evanna.player.equalizer.SoundSettings
import com.google.common.util.concurrent.ListenableFuture
import com.truesample.usbaudio.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlinx.coroutines.runBlocking

@UnstableApi
internal object FloatHeadroomProbe {
    fun run(instrumentation: Instrumentation): String {
        val context = instrumentation.targetContext
        val fixture = File.createTempFile("headroom-", ".wav", context.cacheDir)
        val usb = UsbSink()
        val android = AndroidSink(exact = false)
        var integerSink: AndroidSink? = null
        val owner = UsbSessionOwner(UsbPlaybackController(openAndroidOutput = { exact ->
            AndroidAudioOutput({ format, _ ->
                if (exact) AndroidSink(exact = true, format.significantBits).also { integerSink = it } else android
            }, bitPerfect = exact)
        }, initialUsbPolicy = UsbPlaybackPolicy.COMPATIBILITY) { usb }, object : PlaybackFocus {
            override var held = false
            override fun request(): Boolean { held = true; return true }
            override fun abandon() { held = false }
        })
        fun main(block: () -> Unit) = instrumentation.runOnMainSync { block() }
        fun <T> command(block: () -> ListenableFuture<T>): T {
            var pending: ListenableFuture<T>? = null
            main { pending = block() }
            return checkNotNull(pending).get(10, TimeUnit.SECONDS)
        }
        var player: EvannaPlayer? = null
        var session: MediaSession? = null
        var remote: MediaController? = null
        val savedSound = SoundSettings.config.value
        try {
            main { player = EvannaPlayer(owner); session = MediaSession.Builder(context, player!!).build() }
            val appPlayer = checkNotNull(player)
            val control = command { MediaController.Builder(context, checkNotNull(session).token).buildAsync() }
            remote = control
            fun play(file: File, frames: Long, decoderClips: Long = 0, outputClips: Long = 0) {
                check(command { appPlayer.selectTrack {
                    DecodedAudioTrack.prepare({
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { NativeDecoder.open(it.fd) }
                    })
                } })
                main { check(control.mediaItemCount == 1); control.play() }
                val deadline = SystemClock.elapsedRealtime() + 10000
                var ended = false
                while (!ended && SystemClock.elapsedRealtime() < deadline) {
                    var failure: Exception? = null
                    main {
                        failure = control.playerError
                        ended = control.playbackState == Player.STATE_ENDED
                    }
                    check(failure == null) { "$failure · ${owner.snapshot.value}" }
                    if (!ended) SystemClock.sleep(20)
                }
                val snapshot = owner.snapshot.value
                check(ended && snapshot.framesAccepted == frames) { "Expected $frames completed input frames, got $snapshot" }
                check(snapshot.decoderClippedSamples == decoderClips && snapshot.stats?.clippedSamples == outputClips) {
                    "Unexpected clipping evidence: $snapshot"
                }
            }
            val input = doubleArrayOf(0.001, -0.001, 1.25, -1.25, 0.0, 0.0, 0.002, -0.002)
            val reference = input.map { it * 10.0.pow(-6.0 / 20) }
            fixture.writeBytes(floatWave(input))
            SoundSettings.update { SoundConfig(enabled = true, preampDb = -6f) }
            check(command { appPlayer.openDevice(7) })
            play(fixture, 4)
            check(owner.snapshot.value.eqProcessed && owner.snapshot.value.eqPreampDb == -6f)
            check(usb.floating.size == input.size && usb.floating.zip(reference).all { (a, b) -> abs(a - b) < 1e-12 })
            check(usb.integer.isEmpty())
            check(command { appPlayer.openAndroid() })
            play(fixture, 4)
            check(owner.snapshot.value.eqProcessed && owner.snapshot.value.eqPreampDb == -6f)
            val attenuatedAndroid = android.floating.toList()
            check(attenuatedAndroid.size == input.size && attenuatedAndroid.zip(reference).all { (a, b) ->
                abs(a - b) <= Math.ulp(b.toFloat()).toDouble()
            })
            SoundSettings.update { SoundConfig() }
            play(fixture, 4, outputClips = 2)
            check(android.floating.takeLast(input.size) == input.map { it.coerceIn(-1.0, 1.0).toFloat() })
            check(soundPath(owner.snapshot.value).verdict == "Clipping detected")

            for (bits in listOf(16, 24, 32)) {
                instrumentation.context.assets.open("decoder/stereo-$bits.wav").use { source ->
                    fixture.outputStream().use(source::copyTo)
                }
                val low = 1L shl (32 - bits)
                val expected = listOf(Int.MIN_VALUE.toLong(), 2147483648L - low, -low, low, 0, 0, 3 * low, -5 * low)
                    .map { it.toInt() }
                check(command { appPlayer.openDevice(7) })
                usb.integer.clear()
                play(fixture, 4)
                check(usb.integer == expected) { "$bits-bit USB samples differ" }
                check(command { appPlayer.openAndroid(bitPerfect = true) })
                play(fixture, 4)
                check(integerSink?.integer == expected) { "$bits-bit Android integer mixer samples differ" }
            }
            return "MediaController float WAV 1.25, -6 dB: Android float32 ${attenuatedAndroid[2]}, " +
                "Direct USB writer float64 ${usb.floating[2]}, expected ${reference[2]}; both decoder/output counters zero. " +
                "EQ off: Android clipped two output samples and zero decoder samples. " +
                "16/24/32-bit WAV S32 bytes matched through Direct USB and Android bit-perfect sink. No physical output opened."
        } finally {
            main { remote?.release(); session?.release(); player?.release() }
            runBlocking { check(owner.close()) }
            SoundSettings.update { savedSound }
            fixture.delete()
        }
    }

    private fun floatWave(samples: DoubleArray): ByteArray = ByteBuffer.allocate(44 + samples.size * 8)
        .order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(3); putShort(2); putInt(48000); putInt(48000 * 16); putShort(16); putShort(64)
            put("data".toByteArray()); putInt(samples.size * 8)
            samples.forEach { putDouble(it) }
        }.array()

    private class UsbSink : UsbPlaybackOutput {
        override val description = "Float headroom test sink"
        val floating = mutableListOf<Double>()
        val integer = mutableListOf<Int>()
        private var framesWritten = 0L
        override fun plan(source: PcmFormat) = PlaybackPlan(source.sampleRate, source.significantBits, false, true)
        override fun prepareVolume() = true
        override fun start(source: PcmFormat): StreamInfo {
            framesWritten = 0
            val format = DacFormat(1, 1, 1, 2, 4, source.significantBits, DacFormat.SyncType.SYNC, 1024,
                listOf(source.sampleRate), source.sampleRate, source.sampleRate)
            return StreamInfo(source.sampleRate, source.significantBits, 2, format, source.sampleRate, source.sampleRate, true, false)
        }
        override fun readiness() = UsbPlaybackReadiness(true, true, true)
        override fun stats() = StreamStats(framesWritten, 0, 0, false, framesWritten, framesWritten)
        override fun write(buffer: ByteBuffer, frames: Int): Int {
            check(buffer.capacity() == frames * 8)
            repeat(frames * 2) { integer += buffer.getInt(it * 4) }
            framesWritten += frames
            return frames
        }
        override fun writeFloating(buffer: ByteBuffer, frames: Int): Int {
            check(buffer.capacity() == frames * 16)
            repeat(frames * 2) { floating += buffer.getDouble(it * 8) }
            framesWritten += frames
            return frames
        }
        override fun drain() = true
        override fun stop() = true
        override fun close() = Unit
    }

    private class AndroidSink(private val exact: Boolean, override val encodingBits: Int = 0) : AndroidTrackSink {
        val floating = mutableListOf<Float>()
        val integer = mutableListOf<Int>()
        override val sampleRate get() = if (exact) 44100 else 48000
        override val channels = 2
        override val deviceId = 1
        override val deviceType get() = if (exact) 22 else 2
        override val preferredMixerDeviceId get() = if (exact) deviceId else null
        override val bitPerfect get() = exact
        override val primingFrames = 0
        override val routeChanged = false
        private var framesWritten = 0
        override val playbackHead get() = framesWritten
        override val underruns = 0
        override fun play() { framesWritten = 0 }
        override fun ready() = true
        override fun write(data: FloatArray, offset: Int, count: Int): Int {
            repeat(count) { floating += data[offset + it] }
            framesWritten += count / channels
            return count
        }
        override fun writePcm(data: ByteBuffer, offset: Int, count: Int): Int {
            repeat(count) { integer += data.getInt((offset + it) * 4) }
            framesWritten += count / channels
            return count
        }
        override fun pauseAndFlush() = Unit
        override fun release() = Unit
    }
}


package com.evanna.player.playback

import android.app.Instrumentation
import android.hardware.usb.UsbManager
import android.media.AudioManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.evanna.player.decoder.DecodedAudioTrack
import com.evanna.player.decoder.NativeDecoder
import com.truesample.usbaudio.UsbAudioOutput
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** Short full-file checks of the native decoder and real USB writer, with digital silence. */
internal object UsbRateFramesProbe {
    fun run(instrumentation: Instrumentation): String = runBlocking {
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".sourcesqa"))
        check(!context.getSystemService(AudioManager::class.java).isMusicActive) { "Pause other audio before the frame check" }
        val manager = context.getSystemService(UsbManager::class.java)
        val device = manager.deviceList.values.single(UsbAudioOutput::isUsbAudioOutput)
        check(device.vendorId == 0x31b2 && device.productId == 0x3214 && manager.hasPermission(device)) {
            "Connect one FIIO JD1 and grant USB access in Evanna first"
        }
        val output = UsbPlaybackController(initialFollowSongRate = false, initialStartVolumeDb = USB_START_VOLUME_MIN_DB) {
            openUsbPlaybackOutput(manager, it)
        }
        val fixture = File.createTempFile("jd1-rate-", ".wav", context.cacheDir)
        val durationSeconds = 3
        val passed = mutableListOf<String>()
        fun status(text: String) {
            instrumentation.sendStatus(1, Bundle().apply { putString("progress", text) })
        }
        try {
            check(output.open(device.deviceId)) { output.snapshot.value.toString() }
            for ((sourceRate, outputRate) in listOf(44100 to 44100, 48000 to 48000, 96000 to 48000)) {
                val expected = sourceRate.toLong() * durationSeconds
                val expectedOutput = outputRate.toLong() * durationSeconds
                writeSilence(fixture, sourceRate, expected.toInt())
                DecodedAudioTrack.prepare({
                    ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY).use { NativeDecoder.open(it.fd) }
                }).use { track ->
                    check(output.start(track)) { output.snapshot.value.toString() }
                    val deadline = SystemClock.elapsedRealtime() + 15000
                    while (output.snapshot.value.state != UsbPlaybackState.ENDED) {
                        val snapshot = output.snapshot.value
                        check(SystemClock.elapsedRealtime() < deadline && snapshot.failure == null) { snapshot.toString() }
                        delay(25)
                    }
                    val snapshot = output.snapshot.value
                    val stream = checkNotNull(snapshot.stream)
                    val stats = checkNotNull(snapshot.stats)
                    val evidence = "source=$sourceRate output=${stream.outputRate} clock=${stream.deviceRate} " +
                        "expected=$expected accepted=${snapshot.framesAccepted} expectedOutput=$expectedOutput " +
                        "queued=${stats.framesQueued} submitted=${stats.framesSent} completed=${stats.framesCompleted} " +
                        "drops=${stats.droppedPackets} underruns=${stats.underruns} errors=${stats.transferErrors}"
                    status(evidence)
                    check(snapshot.route == PlaybackRoute.DIRECT_USB && stream.outputRate == outputRate && stream.deviceRate == outputRate) { evidence }
                    check(snapshot.framesAccepted == expected && stats.framesQueued == expectedOutput &&
                        stats.framesSent == expectedOutput && stats.framesCompleted == expectedOutput) { evidence }
                    check(stats.droppedPackets == 0L && stats.underruns == 0L && stats.transferErrors == 0L && !stats.disconnected) { evidence }
                    passed += evidence
                }
            }
            passed.joinToString("\n")
        } finally {
            try { check(output.close()) { "JD1 cleanup failed" } } finally { fixture.delete() }
        }
    }

    private fun writeSilence(file: File, rate: Int, frames: Int) {
        val bytes = frames * 4
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(2); putInt(rate); putInt(rate * 4); putShort(4); putShort(16)
            put("data".toByteArray()); putInt(bytes)
        }
        file.outputStream().use { output ->
            output.write(header.array())
            val silence = ByteArray(16384)
            repeat(bytes / silence.size) { output.write(silence) }
            output.write(silence, 0, bytes % silence.size)
        }
    }
}


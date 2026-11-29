package com.evanna.player.playback

internal fun UsbPlaybackSnapshot.usbSamplePathEligible(): Boolean =
    route == PlaybackRoute.DIRECT_USB && state in listOf(UsbPlaybackState.PLAYING, UsbPlaybackState.DRAINING) &&
        failure == null && readiness.clockConfigured && readiness.feedbackReady && readiness.volumeVerified &&
        source?.strictEligible == true && stream?.bitPerfect == true && stream.processed==false && !eqProcessed &&
        decoderClippedSamples == 0L && usbTransportHealth() == UsbTransportHealth.VERIFIED

internal fun UsbPlaybackSnapshot.confirmedUsbConversionRate(): Int? {
    if (route != PlaybackRoute.DIRECT_USB || failure != null || !readiness.clockConfigured ||
        (state != UsbPlaybackState.PLAYING && state != UsbPlaybackState.DRAINING)) return null
    val inputRate = source?.sampleRate ?: return null
    return stream?.outputRate?.takeIf { it > 0 && it != inputRate }
}

internal enum class UsbTransportHealth(val label: String) {
    CHECKING("Checking"), FAILED("Problem found"), VERIFIED("No problems found")
}

internal fun UsbPlaybackSnapshot.usbTransportHealth(): UsbTransportHealth {
    val counters = stats
    return when {
        failure != null || counters?.let {
            it.disconnected || it.underruns > 0 || it.transferErrors > 0 || it.clippedSamples > 0 || it.droppedPackets > 0
        } == true -> UsbTransportHealth.FAILED
        counters == null || counters.framesSent <= 0 || !readiness.clockConfigured || !readiness.feedbackReady ->
            UsbTransportHealth.CHECKING
        else -> UsbTransportHealth.VERIFIED
    }
}

internal val PcmFormat.originalRate: Int get() = if (codec.startsWith("DSD")) sampleRate * 8 else sampleRate
internal val PcmFormat.originalPrecision: String? get() = when {
    codec.startsWith("DSD") -> "1-bit"
    floatPcmBits != null -> "$floatPcmBits-bit float"
    else -> sourceBits?.let { "$it-bit" }
}

internal fun PcmFormat.sourceLayoutText(): String = listOfNotNull(sourceChannels?.let { "$it channels" }, sourceLayout)
    .joinToString(" · ").ifEmpty { "channel layout unknown" }

internal fun PcmFormat.decoderChange(): String? = when {
    codec.startsWith("DSD") -> "DSD to PCM"
    floatPcmBits != null -> "float PCM processing"
    codec == "EAC3" && (sourceChannels ?: 0) > channels -> {
        val from = sourceLayout ?: "$sourceChannels channels"
        val to = if (channels == 2) "stereo" else "mono"
        "E-AC-3 $from to $to downmix"
    }
    !strictEligible -> "processed decode / S32 quantization"
    else -> null
}

internal fun PcmFormat.decodedPcmText(): String {
    val precision = when {
        floatPcmBits != null -> "float64 · headroom retained through EQ"
        strictEligible -> "S32 container · $significantBits significant bits"
        else -> "processed S32"
    }
    return "$sampleRate Hz · $channels channels · $precision" + (decoderChange()?.let { " · $it" } ?: "")
}

/** [brief] rows are the plain lines of the quality window's Minimal view; the rest are its Advanced rows. */
internal data class SignalStage(val label:String,val value:String,val changed:Boolean=false,val brief:Boolean=false)

/** What changes the samples on Direct USB; the full stage and the short summary both read this one list. */
private fun UsbPlaybackSnapshot.usbConversions(source: PcmFormat, rate: Int, bits: Int): List<String> = buildList {
    source.decoderChange()?.let(::add)
    // The 2 dB is UsbStreamer::kResampleHeadroom: converted audio is turned down so loud masters do not clip.
    if (rate != source.sampleRate) add("resampling ${source.sampleRate} → $rate Hz with 2 dB headroom")
    if (source.floatPcmBits == null && bits < source.significantBits) add("precision reduction ${source.significantBits} → $bits bits")
    if(eqProcessed)add("EQ · preamp $eqPreampDb dB")
    if(crossfeedProcessed)add("crossfeed ${crossfeed.label.lowercase()}")
}

/** The built-in EQ runs before every output, so each route reports it the same way. */
private fun UsbPlaybackSnapshot.eqStatus(): String = if (eqProcessed) "On · preamp $eqPreampDb dB" else "Off"

/** Render typed evidence only: never locations, track IDs or guessed hardware precision. */
internal fun signalStages(snapshot: UsbPlaybackSnapshot): List<SignalStage> = buildList {
    fun stage(label:String,value:String,changed:Boolean=false){add(SignalStage(label,value,changed))}
    val source = snapshot.source
    source?.let {
        stage("Source", "${it.codec} · ${it.originalRate} Hz · ${it.originalPrecision ?: "original precision unknown"} · ${it.sourceLayoutText()}")
        stage("Decoded PCM", it.decodedPcmText(), it.decoderChange() != null)
    }
    if (source != null) {
        stage("Decoder clipping", "${snapshot.decoderClippedSamples} samples", snapshot.decoderClippedSamples > 0)
        snapshot.stats?.let { stage("Output clipping", "${it.clippedSamples} samples", it.clippedSamples > 0) }
    }
    val live = snapshot.state in listOf(UsbPlaybackState.PLAYING, UsbPlaybackState.DRAINING)
    val observed = if (live) "Active" else "Last"
    when (snapshot.route) {
        null -> stage("","No output selected. Select a local file and an output.")
        PlaybackRoute.ANDROID -> if (snapshot.androidStream?.bitPerfect == true) {
            val stream = snapshot.androidStream
            stage("$observed Android mixer input","${stream.sampleRate} Hz · ${stream.bits}-bit integer · ${stream.channels} channels")
            stage("Processing","Android reports its bit-perfect USB mixer for this stream; Evanna sends ${if(snapshot.eqProcessed)"EQ-processed" else "unchanged"} samples. Not verified on hardware by Evanna.",snapshot.eqProcessed)
            stage("Volume","Android does not scale samples on this route; DAC volume behavior is unverified.")
            stage("Equalizer",snapshot.eqStatus(),snapshot.eqProcessed)
            stage("Crossfeed","Off on this route.")
        } else {
            snapshot.androidStream?.let { stage("$observed Android mixer input","${it.sampleRate} Hz · PCM float · ${it.channels} channels",true) }
                ?: stage("Output","Android output selected; stream not started.")
            val input = if (source?.floatPcmBits != null) "Float PCM → Android mixer" else "S32 → float"
            stage("Processing","$input; device rate/precision and mixer processing unknown.",true)
            stage("Volume","Android system volume. No USB sample-path guarantee.")
            stage("Leveling","Off on Android audio.")
            stage("Equalizer",snapshot.eqStatus(),snapshot.eqProcessed)
            stage("Crossfeed","Off on Android audio.")
        }
        PlaybackRoute.DIRECT_USB -> {
            val stream = snapshot.stream
            val plan = snapshot.plan
            if (stream != null) {
                stage("$observed USB output","${stream.outputRate} Hz · ${stream.format.bitResolution}-bit · ${stream.channels} channels",!stream.bitPerfect)
                stage("Device-reported rate","${stream.deviceRate.takeIf { it > 0 }?.let { "$it Hz" } ?: "unknown"}")
                stage("USB endpoint","Interface ${stream.format.interfaceNumber} · alt ${stream.format.altSetting} · endpoint ${stream.format.endpointAddress} · ${stream.format.syncType}")
            } else if (plan != null) stage("Planned USB output","${plan.outputRate} Hz · ${plan.dacBits}-bit",!plan.bitPerfect)
            else stage("Output","USB output selected; format not planned yet.")
            val rate = stream?.outputRate ?: plan?.outputRate
            val bits = stream?.format?.bitResolution ?: plan?.dacBits
            if (source != null && rate != null && bits != null) {
                val processing = snapshot.usbConversions(source, rate, bits)
                stage("Rate","${source.sampleRate} → $rate Hz${if(rate!=source.sampleRate && snapshot.maxUsbRate!=null)" · saved ceiling ${snapshot.maxUsbRate} Hz" else ""}",rate!=source.sampleRate)
                val floatInput = source.floatPcmBits != null
                val reduced = !floatInput && bits < source.significantBits
                val precision = if (floatInput) "Float PCM" else "${source.significantBits} significant bits"
                stage("Bit depth","$precision → $bits output bits${if(reduced)" · reduced precision" else ""}",floatInput || reduced)
                stage("${if (stream == null) "Planned" else observed} processing",processing.ifEmpty {listOf("no sample conversion")}.joinToString("; "),processing.isNotEmpty())
            }
            val waiting=!live || stream==null && plan==null
            val feed=snapshot.crossfeed
            val crossfeed=when {
                feed==com.evanna.player.equalizer.Crossfeed.OFF -> "crossfeed off"
                snapshot.crossfeedProcessed -> "crossfeed ${feed.label.lowercase()} · ${feed.cutHz} Hz · ${feed.feedDb} dB"
                waiting -> "crossfeed ${feed.label.lowercase()} · waiting for the next playback start"
                else -> "crossfeed ${feed.label.lowercase()} · bypassed: stereo songs only"
            }
            stage("Processing controls","${snapshot.eqStatus().let { if (snapshot.eqProcessed) "EQ ${it.lowercase()}" else "EQ off" }} · $crossfeed")
            stage("Leveling",if(snapshot.levelingMode==com.evanna.player.loudness.LevelingMode.OFF)"Off" else
                if(snapshot.leveling.mode!=snapshot.levelingMode)"${snapshot.levelingMode.name.lowercase().replaceFirstChar {it.uppercase()}} selected · waiting for the next playback start."
                else "${snapshot.levelingMode.name.lowercase().replaceFirstChar {it.uppercase()}} · ${snapshot.leveling.offsetDb} dB · DAC hardware volume · ${snapshot.leveling.evidence}. Samples unchanged.")
            stage("Volume","USB hardware volume · ${if (live && snapshot.readiness.volumeVerified) "control readback verified for this stream" else "control unverified for playback"}${snapshot.usbVolume?.let{" · base ${it.currentDb} dB"}.orEmpty()}${snapshot.appliedGainDb?.let {" · applied $it dB"}.orEmpty()}.")
            val readiness=snapshot.readiness
            val health = snapshot.usbTransportHealth()
            stage("Health","${health.label} · Clock ${if(readiness.clockConfigured)"configured" else "unverified"} · feedback ${if(readiness.feedbackReady)"ready" else "unverified"}"+
                (snapshot.stats?.let {" · underruns ${it.underruns} · transfer errors ${it.transferErrors} · dropped packets ${it.droppedPackets}${if(it.disconnected)" · disconnected" else ""}"} ?: " · counters unavailable"),
                health == UsbTransportHealth.FAILED)
            stage("Sample path",if (snapshot.usbSamplePathEligible()) "eligible at USB input; not a physical bit-perfect measurement or a claim about DAC DSP."
                else "no active strict eligibility confirmed.",!snapshot.usbSamplePathEligible())
            if (snapshot.conversionAllowed) stage("","Conversion authorized for this play only; saved USB mode is unchanged.",true)
            if (!snapshot.followSongRate) stage("Follow song rate","off · songs above ${(snapshot.maxUsbRate ?: FOLLOW_SONG_RATE_CAP) / 1000} kHz play at a lower supported rate.")
        }
    }
}

/** A few plain lines for the Minimal view, from the same snapshot as [signalStages]. Same honesty: no physical bit-perfect claim. */
internal fun signalSummary(snapshot: UsbPlaybackSnapshot): List<SignalStage> = buildList {
    fun line(label:String,value:String,changed:Boolean=false){add(SignalStage(label,value,changed,brief=true))}
    val live = snapshot.state in listOf(UsbPlaybackState.PLAYING, UsbPlaybackState.DRAINING)
    val output = if (live) "Output" else "Last output"
    when (snapshot.route) {
        null -> line("","No output selected. Select a local file and an output.")
        PlaybackRoute.ANDROID -> {
            val stream = snapshot.androidStream
            val bitPerfect = stream?.bitPerfect == true
            line(if (stream == null) "Output" else if (live) "Android mixer input" else "Last mixer input",
                if (stream == null) "Android audio · not started" else "${stream.sampleRate} Hz${stream.bits?.let { " · $it-bit" }.orEmpty()}",
                stream != null && !bitPerfect)
            line("Processing",when {
                snapshot.eqProcessed -> if (bitPerfect) "Evanna EQ" else "Evanna EQ, then Android may change the samples"
                bitPerfect -> "None, per Android. Not verified by Evanna"
                else -> "Android may change the samples"
            },!bitPerfect || snapshot.eqProcessed)
            line("Volume",if (bitPerfect) "Not changed by Android. DAC volume not verified" else "Android system volume")
        }
        PlaybackRoute.DIRECT_USB -> {
            val stream = snapshot.stream
            val plan = snapshot.plan
            when {
                stream != null -> line(output,"Direct USB · ${stream.outputRate} Hz · ${stream.format.bitResolution}-bit",!stream.bitPerfect)
                plan != null -> line("Planned output","Direct USB · ${plan.outputRate} Hz · ${plan.dacBits}-bit",!plan.bitPerfect)
                else -> line("Output","Direct USB · not started")
            }
            val source = snapshot.source
            val rate = stream?.outputRate ?: plan?.outputRate
            val bits = stream?.format?.bitResolution ?: plan?.dacBits
            val conversions = if (source != null && rate != null && bits != null) snapshot.usbConversions(source, rate, bits) else emptyList()
            line("Processing",when {
                conversions.isNotEmpty() -> conversions.joinToString("; ").replaceFirstChar { it.uppercase() }
                snapshot.usbSamplePathEligible() -> "None. Samples unchanged at the USB input"
                else -> "Not confirmed yet"
            },conversions.isNotEmpty())
            val level = snapshot.appliedGainDb ?: snapshot.usbVolume?.currentDb
            line("Volume",if (live && snapshot.readiness.volumeVerified && level != null) "DAC hardware volume $level dB" else "DAC hardware volume not confirmed yet")
            if (stream != null) {
                val health = snapshot.usbTransportHealth()
                line("Health", if (health == UsbTransportHealth.FAILED) "Problem found. See Advanced" else health.label,
                    health == UsbTransportHealth.FAILED)
            }
        }
    }
}

internal fun playbackSignalStatus(snapshot:UsbPlaybackSnapshot):String=signalStages(snapshot)
    .joinToString("\n"){if(it.label.isEmpty())it.value else "${it.label}: ${it.value}"}

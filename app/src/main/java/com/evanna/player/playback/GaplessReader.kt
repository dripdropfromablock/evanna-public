package com.evanna.player.playback

import com.evanna.player.network.CancelScope
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CancellationException
import kotlinx.coroutines.*

internal data class GaplessQueue(val queue:PlaybackQueue,val sources:Map<String,()->PcmTrack>,val blockedAfter:Set<String> = emptySet(),
    val networkSources: Map<String, (CancelScope) -> PcmTrack?> = emptyMap()) {
    fun next(id: String): GaplessSource? {
        if(id in blockedAfter)return null
        val index=queue.items.indexOfFirst{it.id==id}
        if(index<0)return null
        val next=queue.copy(index=index).navigationIndex(1,automatic=true)
        val key=queue.items.getOrNull(next)?.id ?: return null
        val local = sources[key]
        val network = networkSources[key]
        return if (local != null || network != null) GaplessSource(key, local, network) else null
    }
}
internal data class GaplessSource(val id: String, val local: (() -> PcmTrack)?, val network: ((CancelScope) -> PcmTrack?)?) {
    fun prepare(cancel: CancelScope): PcmTrack? = local?.invoke() ?: network?.invoke(cancel)
}

internal data class GaplessSegment(val queueId:String,val track:PcmTrack,val startFrame:Long,val startPositionUs:Long=0,
    val playId:String=java.util.UUID.randomUUID().toString())
internal data class GaplessPlayback(val queueId:String,val queue:()->GaplessQueue,val focused:()->Boolean,
    val libraryIds:Map<String,String> = emptyMap())

/** One reader/writer, one prepared successor. No task takes the owner/controller command locks. */
internal class GaplessReader(
    queueId:String,initial:PcmTrack,input:PcmReader,
    private val queue:()->GaplessQueue,private val focused:()->Boolean,private val allowed:(PcmFormat)->Boolean,
    private val completedFrames:()->Long={Long.MAX_VALUE},startPositionUs:Long=0,
    initialPlayId:String=java.util.UUID.randomUUID().toString(),
    private val successorAllowed:suspend (String,PcmTrack)->Boolean={_,_->true},
    private val onCompleted:(GaplessSegment,Long)->Unit={_,_->},
) : PcmReader {
    override val format=initial.format
    override val floating = input.floating
    private val frameBytes = format.channels * (if (floating) 8 else 4)
    override val decoderClippedSamples get() = priorDecoderClips + (current.reader?.decoderClippedSamples ?: 0L)
    private var priorDecoderClips = 0L
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private class Resource(val owned: Boolean, val cancel: CancelScope = CancelScope()) {
        @Volatile var track:PcmTrack?=null
        @Volatile var reader:PcmReader?=null
        var trackClosed=false
    }
    private class Pending(val source: GaplessSource, val resource: Resource) {
        lateinit var job:Job
        var buffer:ByteBuffer?=null
        var count=0
        var failure:Exception?=null
        var compatible=false
    }
    private val resources=CopyOnWriteArrayList<Resource>()
    private var current=Resource(false).also{it.track=initial;it.reader=input;resources+=it}
    private var submittedId=queueId
    private var frames=0L
    private val boundaries=ArrayDeque<GaplessSegment>().apply{add(GaplessSegment(queueId,initial,0,startPositionUs,initialPlayId))}
    private var pending:Pending?=null
    internal val successorPrepared get() = pending?.job?.isCompleted == true
    @Volatile private var cancelled=false
    private var ended=false
    private var first:ByteBuffer?=null
    private var firstCount=0
    private var revisionRetries=0

    @Synchronized fun completed(frame:Long):GaplessSegment {
        while(boundaries.size>1 && boundaries.elementAt(1).startFrame<=frame) {
            val end=boundaries.elementAt(1).startFrame
            onCompleted(boundaries.removeFirst(),end)
        }
        return boundaries.first()
    }
    private fun checkActive(){if(cancelled)throw CancellationException("Sequence cancelled")}
    private fun sameFormat(other:PcmFormat)=other.sampleRate==format.sampleRate &&
        other.channels==format.channels && other.significantBits==format.significantBits &&
        (other.floatPcmBits != null) == floating

    private fun prepare() {
        if(pending!=null || !focused() || !current.track!!.gaplessEligible)return
        val next=queue().next(submittedId) ?: return
        val resource = Resource(true).also { resources += it }
        val work = Pending(next, resource)
        pending=work
        work.job=scope.launch {
            try {
                checkActive()
                val track = next.prepare(resource.cancel)?.also { resource.track = it } ?: return@launch
                checkActive()
                if(!track.gaplessEligible || !sameFormat(track.format) || !allowed(track.format) || !successorAllowed(next.id,track))return@launch
                val input = if (next.network != null) track.open(resource.cancel) else track.open()
                val reader = input.also { resource.reader = it }
                checkActive()
                check(sameFormat(reader.format) && reader.format.sourceBits==track.format.sourceBits &&
                    reader.format.codec==track.format.codec && reader.format.strictEligible==track.format.strictEligible &&
                    reader.floating == floating)
                val capacity=(format.sampleRate/100).coerceIn(1,4096)
                val buffer=ByteBuffer.allocateDirect(capacity * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
                val count=reader.read(buffer,capacity)
                check(count in 1..capacity){"Empty or invalid successor"}
                work.buffer=buffer;work.count=count;work.compatible=true
            }catch(failure:Exception){work.failure=failure}
        }
    }
    override fun read(target:ByteBuffer,maxFrames:Int):Int {
        checkActive()
        if(ended)return 0
        if(firstCount>0) {
            val count=minOf(firstCount,maxFrames)
            target.duplicate().put(checkNotNull(first).duplicate().apply{limit(count * frameBytes)})
            firstCount-=count
            if(firstCount>0) {
                val rest=checkNotNull(first).duplicate().apply{position(count * frameBytes)}.slice().order(ByteOrder.LITTLE_ENDIAN)
                first=rest
            }else first=null
            frames=Math.addExact(frames,count.toLong());prepare();return count
        }
        val count=current.reader!!.read(target,maxFrames)
        checkActive()
        if(count>0){revisionRetries=0;frames=Math.addExact(frames,count.toLong());prepare();return count}
        check(count==0)
        prepare()
        val work=pending
        if(work==null){ended=true;return 0}
        if (work.source.network != null) {
            if (!successorPrepared || !focused() || queue().next(submittedId) != work.source || !work.compatible) {
                // Draining the current song never waits for network I/O.
                work.resource.cancel.cancel()
                work.job.cancel()
                ended = true
                return 0
            }
        } else runBlocking { work.job.join() }
        checkActive()
        val selected=queue().next(submittedId)
        if(focused() && selected!=null && selected != work.source) {
            cleanup(work.resource);pending=null
            if(++revisionRetries<=2)return read(target,maxFrames)
            ended=true;return 0
        }
        if(focused() && selected == work.source && work.failure!=null) {
            cleanup(work.resource);pending=null;throw checkNotNull(work.failure)
        }
        if(!focused() || selected != work.source || !work.compatible) {
            cleanup(work.resource);pending=null;ended=true;return 0
        }
        // The output buffer can contain many tiny songs; bound metadata without sealing the stream.
        val deadline=System.nanoTime()+1_500_000_000L
        while(synchronized(this){boundaries.size>=128}) {
            checkActive();completed(completedFrames())
            check(System.nanoTime()<deadline){"Sequence completion stalled"}
            Thread.sleep(2)
        }
        priorDecoderClips = decoderClippedSamples
        cleanup(current)
        current=work.resource;submittedId=work.source.id;pending=null
        val actual=checkNotNull(current.track)
        val descriptor=object:PcmTrack {
            override val id=actual.id
            override val format=actual.format
            override val seekable=actual.seekable
            override val gaplessEligible=actual.gaplessEligible
            override val loudnessTags=actual.loudnessTags
            override fun open():PcmReader {
                val track=checkNotNull(work.source.prepare(CancelScope()))
                try {
                    check(track.format==format && track.gaplessEligible==gaplessEligible && track.loudnessTags==loudnessTags)
                    val reader=track.open()
                    return object:PcmReader by reader {
                        override fun close(){reader.close();track.closeForRestore()}
                    }
                }catch(failure:Exception){track.closeForRestore();throw failure}
            }
            override fun close()=Unit
        }
        synchronized(this){boundaries.addLast(GaplessSegment(work.source.id,descriptor,frames))}
        first=work.buffer;firstCount=work.count
        return read(target,maxFrames)
    }
    override fun seekTo(positionUs:Long) {
        check(frames==0L && pending==null)
        current.reader!!.seekTo(positionUs)
    }
    override fun requestCancel() {
        cancelled=true
        scope.cancel()
        for (resource in resources) {
            resource.cancel.cancel()
            try { resource.reader?.requestCancel() } catch (_: Exception) { }
        }
    }
    private fun cleanup(resource:Resource) {
        resource.cancel.cancel()
        resource.reader?.close();resource.reader=null
        if(resource.owned && !resource.trackClosed){resource.track?.closeForRestore();resource.trackClosed=true}
        resources.remove(resource)
    }
    override fun close() {
        requestCancel()
        check(runBlocking{withTimeoutOrNull(2000){pending?.job?.join();true}}==true){"Successor preparation still owns resources"}
        var failure:Exception?=null
        for(resource in resources)try{cleanup(resource)}catch(error:Exception){failure=error}
        failure?.let{throw it}
    }
}

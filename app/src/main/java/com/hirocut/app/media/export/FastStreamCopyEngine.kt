package com.hirocut.app.media.export

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import com.hirocut.app.domain.export.ExportFailure
import com.hirocut.app.domain.export.ExportPlan
import com.hirocut.app.domain.export.ExportProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class FastCopyStats(
    val totalMs: Long,
    val readMs: Long,
    val writeMs: Long,
    val stopMs: Long,
    val bufferedSource: Boolean,
)

/**
 * 100% in-process MP4 stream-copy engine using Media3's Mp4Extractor + Mp4Muxer directly
 * on a 2-thread producer-consumer pipeline with:
 * - Large-block Os.pread cache (8 MB) on the SAF ParcelFileDescriptor (zero Binder IPC)
 * - 4 MB sequential write buffer on the output FileChannel (zero per-sample syscalls)
 * - Reusable ByteBuffer packet pool (zero per-sample heap allocations)
 */
@UnstableApi
internal class FastStreamCopyEngine(private val context: Context) {
    private class SamplePacket(var buffer: ByteBuffer, val isEos: Boolean = false) {
        var targetTrack: Int = -1
        var size: Int = 0
        var presentationTimeUs: Long = 0L
        var flags: Int = 0
    }

    private class BufferedPreadReader(
        private val pfd: ParcelFileDescriptor,
        val fileSize: Long,
    ) : AutoCloseable {
        private val fd = pfd.fileDescriptor
        private val cacheSlots = Array(CACHE_SLOTS) { Block(ByteArray(BLOCK_SIZE)) }
        private var accessCounter = 0L

        private class Block(
            val data: ByteArray,
            var blockIndex: Long = -1L,
            var validLength: Int = 0,
            var lastUsed: Long = 0L,
        )

        fun readerAt(startPosition: Long): DataReader = object : DataReader {
            private var pos = startPosition
            override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
                if (readLength == 0) return 0
                if (pos >= fileSize) return C.RESULT_END_OF_INPUT
                val toRead = minOf(readLength.toLong(), fileSize - pos).toInt()
                var remaining = toRead
                var destOffset = offset
                var totalRead = 0
                while (remaining > 0) {
                    val blockIdx = pos / BLOCK_SIZE
                    val inBlockOffset = (pos % BLOCK_SIZE).toInt()
                    val block = getOrLoadBlock(blockIdx) ?: break
                    val available = block.validLength - inBlockOffset
                    if (available <= 0) break
                    val copyLen = minOf(remaining, available)
                    System.arraycopy(block.data, inBlockOffset, buffer, destOffset, copyLen)
                    pos += copyLen
                    destOffset += copyLen
                    remaining -= copyLen
                    totalRead += copyLen
                }
                return if (totalRead == 0) C.RESULT_END_OF_INPUT else totalRead
            }
        }

        private fun getOrLoadBlock(blockIdx: Long): Block? {
            accessCounter++
            var lru = cacheSlots[0]
            for (slot in cacheSlots) {
                if (slot.blockIndex == blockIdx) {
                    slot.lastUsed = accessCounter
                    return slot
                }
                if (slot.lastUsed < lru.lastUsed) lru = slot
            }
            val blockStart = blockIdx * BLOCK_SIZE
            val expected = minOf(BLOCK_SIZE.toLong(), fileSize - blockStart).toInt()
            if (expected <= 0) return null
            var filled = 0
            while (filled < expected) {
                val n = Os.pread(fd, lru.data, filled, expected - filled, blockStart + filled)
                if (n <= 0) break
                filled += n
            }
            if (filled <= 0) return null
            lru.blockIndex = blockIdx
            lru.validLength = filled
            lru.lastUsed = accessCounter
            return lru
        }

        override fun close() {
            runCatching { pfd.close() }
        }

        private companion object {
            const val BLOCK_SIZE = 2 * 1024 * 1024
            const val CACHE_SLOTS = 4
        }
    }

    private class BufferedSeekableMuxerOutput(
        private val fos: FileOutputStream,
    ) : SeekableMuxerOutput {
        private val channel: FileChannel = fos.channel
        private val buffer: ByteBuffer = ByteBuffer.allocateDirect(WRITE_BUFFER_BYTES)
        private var logicalPos: Long = 0L
        private var logicalSize: Long = 0L
        private var open = true

        private fun flush() {
            if (buffer.position() > 0) {
                buffer.flip()
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                buffer.clear()
            }
        }

        override fun write(src: ByteBuffer): Int {
            val count = src.remaining()
            if (count == 0) return 0
            if (count > buffer.remaining()) {
                flush()
            }
            if (count >= buffer.capacity()) {
                while (src.hasRemaining()) {
                    channel.write(src)
                }
            } else {
                buffer.put(src)
            }
            logicalPos += count
            if (logicalPos > logicalSize) logicalSize = logicalPos
            return count
        }

        override fun getPosition(): Long = logicalPos

        override fun setPosition(position: Long) {
            if (position == logicalPos) return
            flush()
            channel.position(position)
            logicalPos = position
        }

        override fun getSize(): Long = logicalSize

        override fun truncate(size: Long) {
            flush()
            channel.truncate(size)
            if (logicalSize > size) logicalSize = size
            if (logicalPos > size) {
                logicalPos = size
                channel.position(size)
            }
        }

        override fun isOpen(): Boolean = open

        override fun close() {
            if (open) {
                open = false
                try {
                    flush()
                } finally {
                    fos.close()
                }
            }
        }

        private companion object {
            const val WRITE_BUFFER_BYTES = 4 * 1024 * 1024
        }
    }

    suspend fun copy(
        plan: ExportPlan,
        output: File,
        onProgress: (Int?) -> Unit,
        onClipProgress: (String, Int, Boolean) -> Unit,
    ): FastCopyStats = coroutineScope {
        val startMs = SystemClock.elapsedRealtime()
        val readNs = AtomicLong(0L)
        val writeNs = AtomicLong(0L)
        val aborted = AtomicBoolean(false)
        val pipelineError = AtomicReference<Throwable?>(null)

        val freeQueue = ArrayBlockingQueue<SamplePacket>(POOL_SIZE)
        val filledQueue = ArrayBlockingQueue<SamplePacket>(POOL_SIZE + 1)
        repeat(POOL_SIZE) {
            freeQueue.put(SamplePacket(ByteBuffer.allocateDirect(INITIAL_BUFFER_BYTES)))
        }
        val eosPacket = SamplePacket(ByteBuffer.allocate(0), isEos = true)

        var preadReader: BufferedPreadReader? = null
        var extractor: Mp4Extractor? = null
        var muxer: Mp4Muxer? = null
        var muxerOpen = false

        fun abortPipeline(cause: Throwable) {
            pipelineError.compareAndSet(null, cause)
            aborted.set(true)
            filledQueue.offer(eosPacket)
        }

        try {
            val uri = Uri.parse(plan.source.uri)
            val wantAudio = plan.spec.audioMime != null

            // Phase 1: Open SAF FD, parse MP4 moov in-process, configure Mp4Muxer.
            var videoTrackId = -1
            var audioTrackId = -1
            var videoFormat: Format? = null
            var audioFormat: Format? = null
            var tracksEnded = false
            var seekMap: SeekMap? = null

            // Mutable state shared only on the single reader thread during Phase 2.
            var activeSegmentIndex = -1
            var activeSegmentId = ""
            var activeInUs = 0L
            var activeOutUs = 0L
            var activeDurationUs = 1L
            var segmentBaseUs = 0L
            var segmentVideoDone = false
            var segmentAudioDone = !wantAudio
            var segmentVideoCount = 0
            var segmentMaxVideoOutPtsUs = 0L
            var lastAudioOutPtsUs = Long.MIN_VALUE
            var lastClipPercent = -1
            val totalSegments = plan.segments.size.coerceAtLeast(1)
            var outVideoTrack = -1
            var outAudioTrack = -1

            val pendingProgress = AtomicReference<Triple<String, Int, Int>?>(null)

            fun emitSample(isVideo: Boolean, staging: ByteArray, sampleStart: Int, size: Int, rawPts: Long, flags: Int) {
                if (activeSegmentIndex < 0 || aborted.get()) return
                if (isVideo) {
                    if (segmentVideoDone || rawPts < activeInUs) return
                    if (rawPts >= activeOutUs) {
                        segmentVideoDone = true
                        return
                    }
                    val relUs = (rawPts - activeInUs).coerceAtLeast(0L)
                    val outPts = segmentBaseUs + relUs
                    if (outPts > segmentMaxVideoOutPtsUs) segmentMaxVideoOutPtsUs = outPts

                    val packet = takePacket(freeQueue, aborted) ?: return
                    fillPacket(packet, staging, sampleStart, size, outVideoTrack, outPts, flags and C.BUFFER_FLAG_KEY_FRAME)
                    putPacket(filledQueue, packet, aborted)
                    segmentVideoCount++

                    val pct = ((relUs * 99L) / activeDurationUs).toInt().coerceIn(0, 99)
                    if (pct > lastClipPercent) {
                        lastClipPercent = pct
                        val overall = ((activeSegmentIndex * 100) + pct) / totalSegments
                        pendingProgress.set(Triple(activeSegmentId, pct, overall))
                    }
                } else if (wantAudio) {
                    if (segmentAudioDone || rawPts < activeInUs) return
                    if (rawPts >= activeOutUs) {
                        segmentAudioDone = true
                        return
                    }
                    val relUs = (rawPts - activeInUs).coerceAtLeast(0L)
                    var outPts = segmentBaseUs + relUs
                    if (outPts <= lastAudioOutPtsUs) outPts = lastAudioOutPtsUs + 1L
                    lastAudioOutPtsUs = outPts

                    val packet = takePacket(freeQueue, aborted) ?: return
                    fillPacket(packet, staging, sampleStart, size, outAudioTrack, outPts, flags and C.BUFFER_FLAG_KEY_FRAME)
                    putPacket(filledQueue, packet, aborted)
                }
            }

            fun createTrackOutput(id: Int, type: Int): TrackOutput = object : TrackOutput {
                private var staging = ByteArray(256 * 1024)
                private var stagingLen = 0
                private val isVideo = type == C.TRACK_TYPE_VIDEO
                private val isAudio = type == C.TRACK_TYPE_AUDIO

                private fun ensureCapacity(needed: Int) {
                    if (needed > MAX_BUFFER_BYTES) {
                        throw ExportFailure(ExportProblem.Processing, "sample size $needed exceeds limit")
                    }
                    if (needed > staging.size) {
                        val nextSize = maxOf(needed, staging.size * 2).coerceAtMost(MAX_BUFFER_BYTES)
                        staging = staging.copyOf(nextSize)
                    }
                }

                override fun format(format: Format) {
                    val mime = format.sampleMimeType
                    if (isVideo && videoTrackId < 0 && MimeTypes.isVideo(mime)) {
                        videoTrackId = id
                        videoFormat = format
                    } else if (isAudio && wantAudio && audioTrackId < 0 && MimeTypes.isAudio(mime)) {
                        audioTrackId = id
                        audioFormat = format
                    }
                }

                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                    if ((isVideo && id != videoTrackId) || (isAudio && id != audioTrackId) || (!isVideo && !isAudio)) {
                        // Discard unused track data into staging[0..length] without growing stagingLen.
                        val skipBuf = ByteArray(minOf(length, 16 * 1024))
                        val n = input.read(skipBuf, 0, skipBuf.size)
                        if (n == C.RESULT_END_OF_INPUT) {
                            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                            throw EOFException()
                        }
                        return n
                    }
                    ensureCapacity(stagingLen + length)
                    val n = input.read(staging, stagingLen, length)
                    if (n == C.RESULT_END_OF_INPUT) {
                        if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                        throw EOFException()
                    }
                    stagingLen += n
                    return n
                }

                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                    if ((isVideo && id != videoTrackId) || (isAudio && id != audioTrackId) || (!isVideo && !isAudio)) {
                        data.skipBytes(length)
                        return
                    }
                    ensureCapacity(stagingLen + length)
                    data.readBytes(staging, stagingLen, length)
                    stagingLen += length
                }

                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    val total = stagingLen
                    stagingLen = 0
                    if (size <= 0 || total < size + offset) return
                    val sampleStart = total - offset - size
                    if (isVideo && id == videoTrackId) {
                        emitSample(true, staging, sampleStart, size, timeUs, flags)
                    } else if (isAudio && wantAudio && id == audioTrackId) {
                        emitSample(false, staging, sampleStart, size, timeUs, flags)
                    }
                }
            }

            val setup = withContext(Dispatchers.IO) {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw ExportFailure(ExportProblem.SourceUnreadable, "unable to open source descriptor")
                val fileSize = Os.fstat(pfd.fileDescriptor).st_size
                if (fileSize <= 0L) {
                    pfd.close()
                    throw ExportFailure(ExportProblem.SourceUnreadable, "invalid source file size=$fileSize")
                }
                val reader = BufferedPreadReader(pfd, fileSize)
                preadReader = reader

                val mp4Extractor = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_DISABLE_ARTWORK_METADATA)
                extractor = mp4Extractor
                mp4Extractor.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput = createTrackOutput(id, type)
                    override fun endTracks() { tracksEnded = true }
                    override fun seekMap(map: SeekMap) { seekMap = map }
                })

                val positionHolder = PositionHolder()
                var pos = 0L
                var input = DefaultExtractorInput(reader.readerAt(0L), 0L, fileSize)
                while (!tracksEnded || seekMap == null) {
                    val res = mp4Extractor.read(input, positionHolder)
                    if (res == Extractor.RESULT_SEEK) {
                        pos = positionHolder.position
                        input = DefaultExtractorInput(reader.readerAt(pos), pos, fileSize)
                    } else if (res == Extractor.RESULT_END_OF_INPUT) {
                        break
                    }
                }

                val vFormat = videoFormat ?: throw ExportFailure(ExportProblem.SourceUnreadable, "no video track in MP4")
                val aFormat = if (wantAudio) audioFormat ?: throw ExportFailure(ExportProblem.SourceUnreadable, "expected audio track missing in MP4") else null
                val map = seekMap ?: throw ExportFailure(ExportProblem.SourceUnreadable, "MP4 seek map unavailable")

                val bufferedOutput = BufferedSeekableMuxerOutput(FileOutputStream(output))
                val mp4Muxer = Mp4Muxer.Builder(bufferedOutput)
                    .setSampleBatchingEnabled(false)
                    .setSampleCopyingEnabled(false)
                    .setAttemptStreamableOutputEnabled(false)
                    .build()
                muxer = mp4Muxer
                muxerOpen = true

                outVideoTrack = mp4Muxer.addTrack(vFormat)
                if (aFormat != null) outAudioTrack = mp4Muxer.addTrack(aFormat)
                if (plan.spec.rotation % 360 != 0) {
                    mp4Muxer.addMetadataEntry(Mp4OrientationData(plan.spec.rotation))
                }

                Triple(reader, mp4Extractor, map)
            }

            val (reader, mp4Extractor, map) = setup
            val activeMuxer = requireNotNull(muxer)

            // Consumer (Writer) thread: drains filledQueue into in-process Mp4Muxer + 4 MB write buffer.
            val writerJob = launch(Dispatchers.IO) {
                var localWriteNs = 0L
                try {
                    while (true) {
                        val packet = filledQueue.poll(100, TimeUnit.MILLISECONDS)
                        if (packet == null) {
                            if (aborted.get()) break
                            continue
                        }
                        if (packet.isEos) break
                        packet.buffer.position(0)
                        packet.buffer.limit(packet.size)
                        val info = BufferInfo(packet.presentationTimeUs, packet.size, packet.flags)
                        val t0 = System.nanoTime()
                        activeMuxer.writeSampleData(packet.targetTrack, packet.buffer, info)
                        localWriteNs += System.nanoTime() - t0
                        freeQueue.put(packet)
                    }
                    writeNs.set(localWriteNs)
                } catch (error: Throwable) {
                    abortPipeline(error)
                    throw error
                }
            }

            // Producer (Reader) thread: demuxes each segment in-process via Mp4Extractor.
            val readerJob = launch(Dispatchers.IO) {
                var localReadNs = 0L
                val positionHolder = PositionHolder()
                try {
                    plan.segments.forEachIndexed { index, segment ->
                        if (aborted.get()) throw CancellationException()
                        activeSegmentIndex = index
                        activeSegmentId = segment.id
                        activeInUs = segment.inUs
                        activeOutUs = segment.outUs
                        activeDurationUs = segment.durationUs.coerceAtLeast(1L)
                        segmentVideoDone = false
                        segmentAudioDone = !wantAudio
                        segmentVideoCount = 0
                        segmentMaxVideoOutPtsUs = segmentBaseUs
                        lastClipPercent = -1

                        val seekPoints = map.getSeekPoints(segment.inUs)
                        val seekPos = seekPoints.first.position
                        val seekTimeUs = seekPoints.first.timeUs
                        mp4Extractor.seek(seekPos, seekTimeUs)
                        var input = DefaultExtractorInput(reader.readerAt(seekPos), seekPos, reader.fileSize)

                        while ((!segmentVideoDone || !segmentAudioDone) && !aborted.get()) {
                            val t0 = System.nanoTime()
                            val res = mp4Extractor.read(input, positionHolder)
                            localReadNs += System.nanoTime() - t0
                            val progressUpdate = pendingProgress.getAndSet(null)
                            if (progressUpdate != null) {
                                withContext(Dispatchers.Main.immediate) {
                                    onClipProgress(progressUpdate.first, progressUpdate.second, false)
                                    onProgress(progressUpdate.third)
                                }
                            }
                            if (res == Extractor.RESULT_SEEK) {
                                val nextPos = positionHolder.position
                                input = DefaultExtractorInput(reader.readerAt(nextPos), nextPos, reader.fileSize)
                            } else if (res == Extractor.RESULT_END_OF_INPUT) {
                                break
                            }
                        }

                        if (aborted.get()) throw pipelineError.get() ?: CancellationException()
                        if (segmentVideoCount == 0) {
                            throw ExportFailure(ExportProblem.FastUnavailable, "fast stream copy produced no video samples for segment ${index + 1}")
                        }
                        segmentBaseUs = maxOf(segmentBaseUs + segment.durationUs, segmentMaxVideoOutPtsUs + 1L)
                        val overallDone = ((index + 1) * 100) / totalSegments
                        withContext(Dispatchers.Main.immediate) {
                            onClipProgress(segment.id, 100, true)
                            onProgress(overallDone)
                        }
                    }
                    readNs.set(localReadNs)
                    filledQueue.put(eosPacket)
                } catch (error: Throwable) {
                    abortPipeline(error)
                    throw error
                }
            }

            readerJob.join()
            writerJob.join()
            pipelineError.get()?.let { throw it }

            val stopStart = SystemClock.elapsedRealtime()
            withContext(Dispatchers.IO) {
                activeMuxer.close()
                muxerOpen = false
            }
            val stopMs = SystemClock.elapsedRealtime() - stopStart

            FastCopyStats(
                totalMs = SystemClock.elapsedRealtime() - startMs,
                readMs = readNs.get() / 1_000_000L,
                writeMs = writeNs.get() / 1_000_000L,
                stopMs = stopMs,
                bufferedSource = true,
            )
        } catch (cancel: CancellationException) {
            aborted.set(true)
            filledQueue.offer(eosPacket)
            throw cancel
        } catch (known: ExportFailure) {
            aborted.set(true)
            filledQueue.offer(eosPacket)
            throw known
        } catch (error: Exception) {
            aborted.set(true)
            filledQueue.offer(eosPacket)
            val problem = if (output.parentFile?.usableSpace?.let { it < 16L * 1024 * 1024 } == true) {
                ExportProblem.InsufficientSpace
            } else {
                ExportProblem.Processing
            }
            throw ExportFailure(problem, "fast stream copy failed: ${error.message}").apply { initCause(error) }
        } finally {
            aborted.set(true)
            filledQueue.offer(eosPacket)
            withContext(NonCancellable + Dispatchers.IO) {
                if (muxerOpen) runCatching { muxer?.close() }
                runCatching { extractor?.release() }
                runCatching { preadReader?.close() }
            }
        }
    }

    private fun takePacket(freeQueue: ArrayBlockingQueue<SamplePacket>, aborted: AtomicBoolean): SamplePacket? {
        while (!aborted.get()) {
            val packet = freeQueue.poll(100, TimeUnit.MILLISECONDS)
            if (packet != null) return packet
        }
        return null
    }

    private fun putPacket(filledQueue: ArrayBlockingQueue<SamplePacket>, packet: SamplePacket, aborted: AtomicBoolean) {
        while (!aborted.get()) {
            if (filledQueue.offer(packet, 100, TimeUnit.MILLISECONDS)) return
        }
    }

    private fun fillPacket(
        packet: SamplePacket,
        staging: ByteArray,
        sampleStart: Int,
        size: Int,
        targetTrack: Int,
        presentationTimeUs: Long,
        flags: Int,
    ) {
        if (packet.buffer.capacity() < size) {
            val newCapacity = maxOf(size, packet.buffer.capacity() * 2).coerceAtMost(MAX_BUFFER_BYTES)
            packet.buffer = ByteBuffer.allocateDirect(newCapacity)
        }
        packet.buffer.clear()
        packet.buffer.put(staging, sampleStart, size)
        packet.targetTrack = targetTrack
        packet.size = size
        packet.presentationTimeUs = presentationTimeUs
        packet.flags = flags
    }

    private companion object {
        const val POOL_SIZE = 32
        const val INITIAL_BUFFER_BYTES = 256 * 1024
        const val MAX_BUFFER_BYTES = 32 * 1024 * 1024
    }
}

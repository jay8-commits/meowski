package com.example.data.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

object MediaMuxerHelper {

    /**
     * Combines a video-only MP4 file and an audio-only M4A file into a single MP4 output file
     * using Android's native MediaExtractor and MediaMuxer.
     */
    fun muxVideoAndAudio(
        videoFile: File,
        audioFile: File,
        outputFile: File,
    ): Boolean {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        return try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIndex = findTrackIndex(videoExtractor, "video/")
            val audioTrackIndex = findTrackIndex(audioExtractor, "audio/")
            if (videoTrackIndex < 0 || audioTrackIndex < 0) {
                return false
            }

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)

            if (outputFile.exists()) outputFile.delete()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxVideoTrack = muxer.addTrack(videoFormat)
            val muxAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val bufferSize = maxOf(
                videoFormat.getIntegerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024),
                audioFormat.getIntegerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024),
                1024 * 1024,
            )
            val buffer = ByteBuffer.allocate(bufferSize)
            val bufferInfo = MediaCodec.BufferInfo()

            val videoSamples = copySamples(videoExtractor, muxer, muxVideoTrack, buffer, bufferInfo)
            val audioSamples = copySamples(audioExtractor, muxer, muxAudioTrack, buffer, bufferInfo)

            if (videoSamples <= 0 || audioSamples <= 0) {
                runCatching { outputFile.delete() }
                return false
            }
            true
        } catch (_: Exception) {
            runCatching { outputFile.delete() }
            false
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix)) {
                return i
            }
        }
        return -1
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxTrackIndex: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
    ): Int {
        var lastPts = -1L
        var count = 0
        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break

            val sampleTime = extractor.sampleTime
            if (sampleTime < 0) break
            // Ensure strictly non-decreasing timestamps required by MediaMuxer
            val safePts = if (sampleTime <= lastPts) lastPts + 1 else sampleTime
            lastPts = safePts

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = safePts
            bufferInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }

            muxer.writeSampleData(muxTrackIndex, buffer, bufferInfo)
            count++
            extractor.advance()
        }
        return count
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, defaultValue: Int): Int {
        return if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(defaultValue) else defaultValue
    }
}

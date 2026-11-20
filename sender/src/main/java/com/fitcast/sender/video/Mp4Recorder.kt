package com.fitcast.sender.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.fitcast.sender.util.FcLog
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Writes the encoded (already cropped) video to an MP4 in Movies/FitCast, so the crop can be checked on any phone without a TV
class Mp4Recorder(private val context: Context) {
    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var firstPtsUs = -1L
    private var gotKeyFrame = false
    @Volatile var samplesWritten = 0
        private set

    // Creates the MediaStore entry
    fun open(): Uri {
        val name = "FitCast_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/FitCast")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val u = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create $name in Movies/FitCast")
        val fd = resolver.openFileDescriptor(u, "rw") ?: error("Could not open $u")
        uri = u
        pfd = fd
        muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        FcLog.i(TAG, "Recording to Movies/FitCast/$name")
        return u
    }

    @Synchronized
    fun onFormat(format: MediaFormat) {
        val m = muxer ?: return
        if (track >= 0) return // the format can be reported twice; the muxer accepts one track
        track = m.addTrack(format)
        m.start()
    }

    @Synchronized
    fun onFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo, keyFrame: Boolean) {
        val m = muxer ?: return
        if (track < 0) return
        if (!gotKeyFrame && !keyFrame) return // an MP4 must start on a sync frame
        gotKeyFrame = true
        if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs
        val out = MediaCodec.BufferInfo()
        out.set(info.offset, info.size, info.presentationTimeUs - firstPtsUs, info.flags)
        m.writeSampleData(track, buffer, out)
        samplesWritten++
    }

    // Finalises the file and makes it visible in the gallery
    @Synchronized
    fun close(): Uri? {
        val m = muxer
        muxer = null
        var ok = false
        try {
            if (m != null && track >= 0 && samplesWritten > 0) {
                m.stop()
                ok = true
            }
        } catch (e: Exception) {
            FcLog.w(TAG, "Muxer stop failed", e)
        } finally {
            try { m?.release() } catch (ignored: Exception) {}
            try { pfd?.close() } catch (ignored: Exception) {}
        }
        val u = uri ?: return null
        val resolver = context.contentResolver
        return if (ok) {
            resolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            FcLog.i(TAG, "Saved $samplesWritten frames to $u")
            u
        } else {
            resolver.delete(u, null, null)
            null
        }
    }

    companion object {
        private const val TAG = "Recorder"
    }
}

package com.anxdroid.tombonotes.core.media

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import java.io.File

/** Riproduce una clip m4a dai byte in memoria (nessun file in chiaro su disco). */
object ClipPlayer {
    fun prepare(bytes: ByteArray, onCompletion: () -> Unit = {}): MediaPlayer = MediaPlayer().apply {
        setDataSource(object : MediaDataSource() {
            override fun readAt(pos: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (pos >= bytes.size) return -1
                val n = minOf(size, bytes.size - pos.toInt())
                System.arraycopy(bytes, pos.toInt(), buffer, offset, n)
                return n
            }
            override fun getSize() = bytes.size.toLong()
            override fun close() = Unit
        })
        setOnCompletionListener { onCompletion() }
        prepare()
    }
}

/** Registratore AAC mono 44,1 kHz / 48 kbps; il file temporaneo viene cancellato appena letto. */
class ClipRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    val isRecording get() = recorder != null

    fun start(): Result<Unit> = runCatching {
        val f = File.createTempFile("clip", ".m4a", context.cacheDir)
        @Suppress("DEPRECATION")
        val r = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioChannels(1)
        r.setAudioSamplingRate(44_100)
        r.setAudioEncodingBitRate(48_000)
        r.setOutputFile(f.absolutePath)
        r.prepare(); r.start()
        recorder = r; file = f
    }

    /** Ferma e restituisce i byte, oppure null se la registrazione è troppo breve. */
    fun stop(): ByteArray? {
        val r = recorder ?: return null
        val f = file
        recorder = null; file = null
        val ok = runCatching { r.stop() }.isSuccess
        r.release()
        val bytes = if (ok) f?.takeIf { it.exists() && it.length() > 0 }?.readBytes() else null
        f?.delete()
        return bytes
    }

    fun cancel() { stop() }
}

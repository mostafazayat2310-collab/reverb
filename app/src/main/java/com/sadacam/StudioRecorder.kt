package com.sadacam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.*
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

class StudioRecorder(
    private val context: Context,
    private val dsp: VocalDspProcessor,
    private val width: Int = 1080,
    private val height: Int = 1920,
    private val onMeterUpdate: (Float) -> Unit,
    private val onSaved: (String) -> Unit
) {
    @Volatile var monitorEnabled: Boolean = false

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var muxer: MediaMuxer? = null

    private var inputSurface: Surface? = null
    private var videoTrackIdx = -1
    private var audioTrackIdx = -1
    private var muxerStarted = false
    private val muxerLock = Any()

    private val isRecording = AtomicBoolean(false)
    private var tempFile: File? = null

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(): Surface {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        tempFile = File(context.cacheDir, "SadaStudio_$ts.mp4")

        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }

        val sampleRate = 44100
        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, 4096)
        )

        if (dsp.mode != AudioMode.RAW && NoiseSuppressor.isAvailable()) {
            try {
                noiseSuppressor = NoiseSuppressor.create(audioRecord!!.audioSessionId)?.apply {
                    enabled = true
                }
            } catch (_: Exception) {}
        }

        val minOutBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minOutBuf, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }

        muxer = MediaMuxer(tempFile!!.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrackIdx = -1
        audioTrackIdx = -1
        muxerStarted = false

        dsp.reset()
        isRecording.set(true)
        audioRecord?.startRecording()

        videoThread = Thread { drainVideo() }.apply { start() }
        audioThread = Thread { runAudioLoop() }.apply { start() }

        return inputSurface!!
    }

    private fun drainVideo() {
        val codec = videoEncoder ?: return
        val info = MediaCodec.BufferInfo()
        var firstPtsUs = -1L

        while (isRecording.get()) {
            drainVideoOnce(codec, info) { pts ->
                if (firstPtsUs < 0) firstPtsUs = pts
                pts - firstPtsUs
            }
        }
        try {
            codec.signalEndOfInputStream()
            var loops = 0
            while (loops < 60) {
                loops++
                if (drainVideoOnce(codec, info) { pts ->
                        if (firstPtsUs < 0) firstPtsUs = pts
                        pts - firstPtsUs
                    }) break
            }
        } catch (_: Exception) {}
    }

    private fun drainVideoOnce(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        normalizePts: (Long) -> Long
    ): Boolean {
        val outIdx = codec.dequeueOutputBuffer(info, 10_000)
        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            synchronized(muxerLock) {
                if (videoTrackIdx < 0) {
                    videoTrackIdx = muxer!!.addTrack(codec.outputFormat)
                    tryStartMuxer()
                }
            }
            return false
        }
        if (outIdx >= 0) {
            val buf = codec.getOutputBuffer(outIdx)
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (buf != null && !isConfig && info.size > 0) {
                synchronized(muxerLock) {
                    if (muxerStarted) {
                        val fixedInfo = MediaCodec.BufferInfo().apply {
                            set(info.offset, info.size, normalizePts(info.presentationTimeUs), info.flags)
                        }
                        buf.position(fixedInfo.offset)
                        buf.limit(fixedInfo.offset + fixedInfo.size)
                        muxer?.writeSampleData(videoTrackIdx, buf, fixedInfo)
                    }
                }
            }
            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            codec.releaseOutputBuffer(outIdx, false)
            return eos
        }
        return false
    }

    private fun runAudioLoop() {
        val codec = audioEncoder ?: return
        val rec = audioRecord ?: return
        val frameSize = 1024
        val sampleRate = 44100
        val monoBuf = ShortArray(frameSize)
        val stereoBuf = ShortArray(frameSize * 2)
        val info = MediaCodec.BufferInfo()
        var totalFrames = 0L

        while (isRecording.get()) {
            val read = rec.read(monoBuf, 0, frameSize)
            if (read > 0) {
                val level = dsp.processBuffer(monoBuf, read, stereoBuf)
                onMeterUpdate(level)

                if (monitorEnabled) {
                    audioTrack?.write(stereoBuf, 0, read * 2)
                }

                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    for (i in 0 until read * 2) {
                        val s = stereoBuf[i].toInt()
                        inBuf.put((s and 0xFF).toByte())
                        inBuf.put(((s ushr 8) and 0xFF).toByte())
                    }
                    val ptsUs = totalFrames * 1_000_000L / sampleRate
                    totalFrames += read
                    codec.queueInputBuffer(inIdx, 0, read * 4, ptsUs, 0)
                }
            }
            drainAudioOnce(codec, info)
        }

        try {
            val inIdx = codec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val ptsUs = totalFrames * 1_000_000L / sampleRate
                codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            var loops = 0
            while (loops < 40) {
                loops++
                if (drainAudioOnce(codec, info)) break
            }
        } catch (_: Exception) {}
    }

    private fun drainAudioOnce(codec: MediaCodec, info: MediaCodec.BufferInfo): Boolean {
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 0)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (audioTrackIdx < 0) {
                            audioTrackIdx = muxer!!.addTrack(codec.outputFormat)
                            tryStartMuxer()
                        }
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && !isConfig && info.size > 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer?.writeSampleData(audioTrackIdx, outBuf, info)
                            }
                        }
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(outIdx, false)
                    if (eos) return true
                }
                else -> return false
            }
        }
    }

    private fun tryStartMuxer() {
        if (!muxerStarted && videoTrackIdx >= 0 && audioTrackIdx >= 0) {
            muxer?.start()
            muxerStarted = true
        }
    }

    fun stop() {
        if (!isRecording.getAndSet(false)) return
        try {
            videoThread?.join(2000)
            audioThread?.join(2000)
        } catch (_: InterruptedException) {}

        try { noiseSuppressor?.release() } catch (_: Exception) {}
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop(); audioEncoder?.release() } catch (_: Exception) {}
        try {
            if (muxerStarted) muxer?.stop()
            muxer?.release()
        } catch (_: Exception) {}

        tempFile?.let { saveToGallery(it) }
    }

    private fun saveToGallery(file: File) {
        if (!file.exists() || file.length() == 0L) return
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SadaStudio")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
        resolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { it.copyTo(out) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        file.delete()
        onSaved(file.name)
    }
}

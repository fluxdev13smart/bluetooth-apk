package com.example.btchat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import com.example.btchat.core.Adpcm
import com.example.btchat.core.ScreenShare
import com.example.btchat.core.ShareMath
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/**
 * The sharing side of a screen share: turns the screen into H.264 and the phone's sound into ADPCM,
 * and hands both to [ScreenShare] to go out over Bluetooth.
 *
 * Bluetooth is slow, so the picture is small (long side 960 px, 15 fps) and the bitrate follows
 * the link: if sending keeps blocking we lower it, if there is plenty of room we raise it again.
 */
class Capture(
    private val ctx: Context,
    private val projection: MediaProjection,
    wantAudio: Boolean
) {
    /** Sound can only be captured on Android 10+ and with the microphone permission (the system uses it for this too). */
    val audioPossible: Boolean = wantAudio && Build.VERSION.SDK_INT >= 29 &&
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @Volatile private var running = false
    @Volatile private var restart = false
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var curW = 0
    @Volatile private var curH = 0
    private var density = 320
    private val displays = ctx.getSystemService(DisplayManager::class.java)

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            // The phone was rotated: restart the encoder at the new shape.
            if (displayId == Display.DEFAULT_DISPLAY && running && size() != (curW to curH)) restart = true
        }
    }

    /** Size of the video we send, matching the current shape of the screen. */
    fun size(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val d = displays.getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        density = dm.densityDpi
        return ShareMath.encodedSize(dm.widthPixels, dm.heightPixels, MAX_EDGE)
    }

    /** Starts sending. Returns at once; the work happens on its own threads. */
    fun start() {
        if (running) return
        running = true
        displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        thread(name = "share-video", isDaemon = true) { videoLoop() }
        if (audioPossible) thread(name = "share-audio-in", isDaemon = true) { audioLoop() }
    }

    /** Stops sending. Doesn't wait: each thread cleans up after itself as soon as it notices. */
    fun stop() {
        running = false
        try { displays.unregisterDisplayListener(listener) } catch (_: Exception) {}
    }

    /** The viewer lost its picture: make the encoder produce a full frame right away. */
    fun requestKeyFrame() {
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- video

    private fun format(w: Int, h: Int, bitrate: Int): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // A still screen produces no new pictures. Repeating the last one keeps the stream alive and
            // makes sure a viewer who joins late still gets a key frame within two seconds.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 150_000L)
            // Not public on every Android version; encoders that don't know the key ignore it.
            setFloat("max-fps-to-encoder", FPS.toFloat())
        }

    private fun videoLoop() {
        var bitrate = START_BITRATE
        try {
            while (running) {
                restart = false
                val (w, h) = size()
                val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                var surface: Surface? = null
                var display: VirtualDisplay? = null
                try {
                    enc.configure(format(w, h, bitrate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    surface = enc.createInputSurface()
                    enc.start()
                    codec = enc
                    display = projection.createVirtualDisplay(
                        "btchat-share", w, h, density,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
                    )
                    curW = w
                    curH = h
                    // Tell the viewer the size right away; the codec's own setup data follows when the encoder produces it.
                    if (!ScreenShare.sendConfig(w, h, ByteArray(0))) return
                    bitrate = pump(enc, w, h, bitrate)
                } finally {
                    codec = null
                    try { display?.release() } catch (_: Exception) {}
                    try { enc.stop() } catch (_: Exception) {}
                    try { enc.release() } catch (_: Exception) {}
                    try { surface?.release() } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            if (running) ScreenShare.captureFailed("Couldn't capture the screen on this phone")
        }
    }

    /** Moves encoded pictures to the link until we are told to stop or the screen changes shape. Returns the bitrate we ended at. */
    private fun pump(enc: MediaCodec, w: Int, h: Int, startBitrate: Int): Int {
        val info = MediaCodec.BufferInfo()
        var bitrate = startBitrate
        var windowStart = System.nanoTime()
        var blocked = 0L
        while (running && !restart) {
            val i = enc.dequeueOutputBuffer(info, 50_000)
            if (i < 0) continue
            val data: ByteArray?
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (info.size > 0) {
                val buf = enc.getOutputBuffer(i)
                if (buf != null) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    data = ByteArray(info.size)
                    buf.get(data)
                } else {
                    data = null
                }
            } else {
                data = null
            }
            enc.releaseOutputBuffer(i, false)
            if (data == null) continue

            val t0 = System.nanoTime()
            val ok = if (isConfig) ScreenShare.sendConfig(w, h, data) else ScreenShare.sendVideo(isKey, data)
            val t1 = System.nanoTime()
            if (!ok) {
                running = false
                break
            }
            blocked += t1 - t0

            // Every two seconds, compare how long we spent waiting on the link with how long went by.
            if (t1 - windowStart > 2_000_000_000L) {
                val ratio = blocked.toDouble() / (t1 - windowStart)
                val next = when {
                    ratio > 0.6 -> max(MIN_BITRATE, bitrate * 3 / 4)
                    ratio < 0.15 -> min(MAX_BITRATE, bitrate * 11 / 10)
                    else -> bitrate
                }
                if (next != bitrate) {
                    bitrate = next
                    try {
                        enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate) })
                    } catch (_: Exception) {}
                }
                windowStart = t1
                blocked = 0L
            }
        }
        return bitrate
    }

    // ---------------------------------------------------------------- sound

    private fun audioLoop() {
        var rec: AudioRecord? = null
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Adpcm.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val min = AudioRecord.getMinBufferSize(Adpcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // Half a second of room, so a slow moment on the link doesn't lose sound.
            val r = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(max(min, Adpcm.SAMPLE_RATE))
                .build()
            rec = r
            r.startRecording()
            val pcm = ShortArray(Adpcm.BLOCK_SAMPLES)
            val out = ByteArray(Adpcm.BLOCK_BYTES)
            val enc = Adpcm.Encoder()
            while (running) {
                var got = 0
                while (got < pcm.size && running) {
                    val n = r.read(pcm, got, pcm.size - got)
                    if (n < 0) return
                    got += n
                }
                if (got < pcm.size) break
                val len = enc.encode(pcm, out)
                if (!ScreenShare.sendAudio(out, len)) break
            }
        } catch (_: Exception) {
            // Sound is a bonus. If it can't be captured, the picture carries on without it.
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
        }
    }

    private companion object {
        const val MAX_EDGE = 960
        const val FPS = 15
        const val START_BITRATE = 400_000
        const val MIN_BITRATE = 120_000
        const val MAX_BITRATE = 700_000
    }
}

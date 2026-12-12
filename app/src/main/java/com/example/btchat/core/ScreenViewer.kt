package com.example.btchat.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * The watching side of a screen share: decodes the H.264 stream onto a Surface and plays the sound.
 *
 * Everything that touches the decoder happens on one thread. The Bluetooth read loop only drops
 * packets into a queue, so a slow decoder can never stall chat or file transfers.
 */
object ScreenViewer {
    @Volatile private var session: ViewSession? = null

    /** Mutes the sound of the share. */
    @Volatile var muted = false

    fun start() {
        session?.stop()
        muted = false
        session = ViewSession().also { it.begin() }
    }

    fun stop() {
        session?.stop()
        session = null
    }

    /** The video view got its Surface. */
    fun attach(surface: Surface) {
        session?.setSurface(surface)
    }

    /** The video view lost its Surface. Returns once the decoder let go of it. */
    fun detach() {
        session?.setSurface(null)
    }

    fun onConfig(w: Int, h: Int, data: ByteArray) {
        session?.post(Cmd.Config(w, h, data))
    }

    fun onFrame(data: ByteArray, key: Boolean) {
        session?.post(Cmd.Frame(data, key))
    }

    fun onAudio(block: ByteArray, len: Int) {
        val out = ShortArray(Adpcm.BLOCK_SAMPLES)
        val n = Adpcm.decode(block, len, out)
        if (n > 0) session?.audio?.put(if (n == out.size) out else out.copyOf(n))
    }
}

private sealed interface Cmd {
    class Config(val w: Int, val h: Int, val data: ByteArray) : Cmd
    class Frame(val data: ByteArray, val key: Boolean) : Cmd
    class Surf(val surface: Surface?, val done: CountDownLatch?) : Cmd
    data object Quit : Cmd
}

private class ViewSession {
    private val cmds = LinkedBlockingQueue<Cmd>(120)
    private val thread = Thread({ loop() }, "share-view").apply { isDaemon = true }
    val audio = AudioOut()
    @Volatile private var alive = true

    fun begin() {
        audio.begin()
        thread.start()
    }

    fun stop() {
        alive = false
        audio.stop()
        cmds.clear()
        cmds.offer(Cmd.Quit)
    }

    /**
     * Frames that don't fit are dropped, and then every picture is dropped until the next key frame,
     * so the decoder never sees a stream with a hole in it. We ask the sharer for that key frame.
     */
    fun post(c: Cmd) {
        if (!alive) return
        if (c is Cmd.Frame) {
            if (dropUntilKey && !c.key) return
            if (c.key) dropUntilKey = false
            if (!cmds.offer(c)) {
                dropUntilKey = true
                ScreenShare.requestKeyFrame()
            }
            return
        }
        cmds.offer(c)
    }

    @Volatile private var dropUntilKey = false

    fun setSurface(s: Surface?) {
        if (!alive) return
        if (s == null) {
            // The surface is only valid until surfaceDestroyed returns, so wait for the decoder to let go.
            val done = CountDownLatch(1)
            if (cmds.offer(Cmd.Surf(null, done), 500, TimeUnit.MILLISECONDS)) done.await(800, TimeUnit.MILLISECONDS)
        } else {
            cmds.offer(Cmd.Surf(s, null))
        }
    }

    private fun loop() {
        var surface: Surface? = null
        var cfgW = 0
        var cfgH = 0
        var haveCfg = false
        var dec: MediaCodec? = null
        var needKey = true
        var failures = 0
        val info = MediaCodec.BufferInfo()

        fun release() {
            dec?.let {
                try { it.stop() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }
            dec = null
        }

        fun build(): Boolean {
            val s = surface
            if (s == null || !s.isValid || !haveCfg) return false
            return try {
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, cfgW, cfgH)
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (android.os.Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                val d = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                d.configure(fmt, s, null, 0)
                d.start()
                dec = d
                needKey = true
                true
            } catch (e: Exception) {
                release()
                false
            }
        }

        fun feed(d: MediaCodec, data: ByteArray, flags: Int): Boolean {
            val i = d.dequeueInputBuffer(20_000)
            if (i < 0) return false
            val b = d.getInputBuffer(i) ?: return false
            b.clear()
            if (data.size > b.capacity()) return false
            b.put(data)
            d.queueInputBuffer(i, 0, data.size, System.nanoTime() / 1000, flags)
            return true
        }

        fun drain(d: MediaCodec) {
            while (true) {
                val o = d.dequeueOutputBuffer(info, 0)
                if (o >= 0) {
                    d.releaseOutputBuffer(o, true)
                    failures = 0
                } else if (o != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    break
                }
            }
        }

        /** Something went wrong with the decoder: start over from the next key frame, or give up if it keeps happening. */
        fun recover() {
            release()
            failures++
            if (failures >= 4) {
                alive = false
                ScreenShare.stopWatching()
                Engine.toast("This phone couldn't play the shared screen")
                return
            }
            if (build()) ScreenShare.requestKeyFrame()
        }

        try {
            while (alive) {
                val c = cmds.poll(50, TimeUnit.MILLISECONDS)
                try {
                    when (c) {
                        null -> {}
                        is Cmd.Quit -> break
                        is Cmd.Surf -> {
                            surface = c.surface
                            release()
                            if (surface != null && build()) ScreenShare.requestKeyFrame()
                            c.done?.countDown()
                        }
                        is Cmd.Config -> {
                            val sizeChanged = !haveCfg || c.w != cfgW || c.h != cfgH
                            cfgW = c.w
                            cfgH = c.h
                            haveCfg = true
                            if (sizeChanged) {
                                release()
                                build()
                            }
                            val d = dec
                            if (d != null && c.data.isNotEmpty() && !feed(d, c.data, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) recover()
                        }
                        is Cmd.Frame -> {
                            val d = dec
                            if (d != null) {
                                if (needKey && !c.key) {
                                    // can't start in the middle of a group of pictures
                                } else {
                                    needKey = false
                                    val flags = if (c.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                    if (!feed(d, c.data, flags)) {
                                        needKey = true
                                        ScreenShare.requestKeyFrame()
                                    }
                                }
                            }
                        }
                    }
                    dec?.let { drain(it) }
                } catch (e: Exception) {
                    if (c is Cmd.Surf) c.done?.countDown()
                    if (alive) recover()
                }
            }
        } finally {
            release()
            audio.stop()
            // Anybody still waiting for the surface to be released can go on.
            while (true) {
                val c = cmds.poll() ?: break
                if (c is Cmd.Surf) c.done?.countDown()
            }
        }
    }
}

/** Plays the decoded sound. Runs on its own thread so a blocking write can never hold up the Bluetooth reader. */
private class AudioOut {
    private val queue = LinkedBlockingQueue<ShortArray>(40)
    @Volatile private var alive = true
    private val thread = Thread({ loop() }, "share-audio-out").apply { isDaemon = true }

    fun begin() = thread.start()

    fun stop() {
        alive = false
        thread.interrupt()
    }

    /** When we fall behind, the oldest sound goes first. */
    fun put(block: ShortArray) {
        if (!alive) return
        if (!queue.offer(block)) {
            queue.poll()
            queue.offer(block)
        }
    }

    private fun loop() {
        var track: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(Adpcm.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(Adpcm.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(max(min, Adpcm.SAMPLE_RATE)) // about half a second
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            var started = false
            while (alive) {
                val first = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (!started) {
                    // Let a few blocks pile up first so a small hiccup doesn't crackle.
                    val until = System.currentTimeMillis() + 120
                    while (queue.size < 3 && System.currentTimeMillis() < until) Thread.sleep(10)
                    track.play()
                    started = true
                }
                var blk: ShortArray? = first
                while (blk != null) {
                    if (!ScreenViewer.muted) track.write(blk, 0, blk.size)
                    blk = queue.poll()
                }
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
            // Sound is a bonus. If it can't play, the picture carries on.
        } finally {
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }
}

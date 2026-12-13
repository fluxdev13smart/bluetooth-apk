package com.example.btchat.core

import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.example.btchat.Capture
import com.example.btchat.Notifier
import com.example.btchat.RemoteControlService
import com.example.btchat.ShareService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Where a screen share stands. One share at a time per link, in either direction.
 *
 * Sharer:  Preparing (system dialog / service starting) -> Offering (waiting for the viewer) -> Sharing
 * Viewer:  Incoming (an offer is waiting for a decision) -> Watching
 * Asking:  I asked the other phone to share its screen; Asked: the other phone asked me.
 */
enum class SharePhase { Idle, Asking, Asked, Preparing, Offering, Sharing, Incoming, Watching }

data class ShareState(
    val phase: SharePhase = SharePhase.Idle,
    val width: Int = 0,
    val height: Int = 0,
    /** The sharer is sending sound. */
    val audio: Boolean = false,
    /** The sharer lets the viewer control this screen. */
    val control: Boolean = false
)

/**
 * Screen sharing over the existing Bluetooth link: the share protocol, plus the glue between
 * the capture side (ShareService / Capture) and the viewing side (ScreenViewer).
 *
 * Frames added on top of the chat protocol (all other frame types are untouched):
 *   OFFER   sharer -> viewer   [w:u16][h:u16][flags:u8]  flags: 1 = sound, 2 = remote control allowed
 *   ASK     viewer -> sharer   (empty) "please share your screen"
 *   ACCEPT  viewer -> sharer   (empty) start sending
 *   DECLINE either way         (empty) no thanks / busy
 *   STOP    either way         (empty) the share is over
 *   CONFIG  sharer -> viewer   [w:u16][h:u16][len:i32][H.264 SPS/PPS, may be empty]
 *   FRAME   sharer -> viewer   [flags:u8 (1 = key frame)][len:i32][H.264 access unit]
 *   AUDIO   sharer -> viewer   [len:u16][one ADPCM block]
 *   KEYREQ  viewer -> sharer   (empty) send a key frame now
 *   CTL     viewer -> sharer   [kind:u8] + per kind: tap/long = 2 floats, swipe = 4 floats + u16 ms, keys = nothing
 *
 * Phones running an older BT Chat would drop the link on these frame types, so nothing here is sent
 * unless the other side said hello with protocol version 2 or higher.
 */
object ScreenShare {
    private const val T_OFFER = 9
    private const val T_ASK = 10
    private const val T_ACCEPT = 11
    private const val T_DECLINE = 12
    private const val T_STOP = 13
    private const val T_CONFIG = 14
    private const val T_FRAME = 15
    private const val T_AUDIO = 16
    private const val T_KEYREQ = 17
    private const val T_CTL = 18

    private const val C_TAP = 0
    private const val C_LONG = 1
    private const val C_SWIPE = 2
    private const val C_BACK = 3
    private const val C_HOME = 4
    private const val C_RECENTS = 5

    private const val MAX_CONFIG = 64 * 1024
    private const val MAX_FRAME = 2 * 1024 * 1024
    private const val OFFER_TIMEOUT_MS = 60_000L

    const val MIN_PEER_VERSION = 2

    private val _state = MutableStateFlow(ShareState())
    val state: StateFlow<ShareState> = _state

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    @Volatile private var capture: Capture? = null
    private var offerTimeout: Runnable? = null
    @Volatile private var lastKeyReq = 0L

    // ---------------------------------------------------------------- small helpers

    private fun phase() = _state.value.phase

    /** Atomically moves from one of [from] to [to]. */
    private fun move(from: Set<SharePhase>, to: ShareState): Boolean = synchronized(lock) {
        if (_state.value.phase in from) {
            _state.value = to
            true
        } else {
            false
        }
    }

    private fun sendLater(block: DataOutputStream.() -> Unit) {
        io.execute { Engine.sendFrame(block) }
    }

    private fun other() = Engine.peerName()

    /** True when a screen share can be used right now. Otherwise tells the user why. */
    fun ready(): Boolean {
        val st = Engine.state.value
        if (st.link !is Link.Connected) {
            Engine.toast("Connect to a phone first")
            return false
        }
        if (st.peerVersion < MIN_PEER_VERSION) {
            Engine.toast("${other()} needs the latest BT Chat to share screens")
            return false
        }
        if (phase() != SharePhase.Idle && phase() != SharePhase.Asked) {
            Engine.toast("A screen share is already going")
            return false
        }
        return true
    }

    private fun alertIfHidden(text: String) {
        if (!Engine.isUiVisible()) Notifier.message(Engine.appContext(), other(), text)
    }

    // ---------------------------------------------------------------- viewer side: asking, answering offers

    /** Asks the other phone to share its screen with us. */
    fun ask() {
        if (!ready() || phase() != SharePhase.Idle) return
        if (!move(setOf(SharePhase.Idle), ShareState(SharePhase.Asking))) return
        sendLater { writeByte(T_ASK) }
    }

    fun cancelAsk() {
        if (move(setOf(SharePhase.Asking), ShareState())) sendLater { writeByte(T_STOP) }
    }

    fun acceptIncoming() {
        val cur = _state.value
        if (!move(setOf(SharePhase.Incoming), cur.copy(phase = SharePhase.Watching))) return
        ScreenViewer.start()
        sendLater { writeByte(T_ACCEPT) }
    }

    fun declineIncoming() {
        if (move(setOf(SharePhase.Incoming), ShareState())) sendLater { writeByte(T_DECLINE) }
    }

    fun stopWatching() {
        if (move(setOf(SharePhase.Watching), ShareState())) {
            ScreenViewer.stop()
            sendLater { writeByte(T_STOP) }
        }
    }

    /** The viewer lost the picture (new surface, dropped frames): ask for a fresh key frame. At most once a second. */
    fun requestKeyFrame() {
        val t = System.currentTimeMillis()
        if (t - lastKeyReq < 1000) return
        lastKeyReq = t
        if (phase() == SharePhase.Watching) sendLater { writeByte(T_KEYREQ) }
    }

    // ---------------------------------------------------------------- viewer side: remote control

    private fun control(body: DataOutputStream.() -> Unit) {
        val st = _state.value
        if (st.phase != SharePhase.Watching || !st.control) return
        sendLater {
            writeByte(T_CTL)
            body()
        }
    }

    /** Coordinates are fractions (0..1) of the shared picture. */
    fun sendTap(x: Float, y: Float) = control { writeByte(C_TAP); writeFloat(x); writeFloat(y) }

    fun sendLongPress(x: Float, y: Float) = control { writeByte(C_LONG); writeFloat(x); writeFloat(y) }

    fun sendSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Int) = control {
        writeByte(C_SWIPE)
        writeFloat(x1); writeFloat(y1); writeFloat(x2); writeFloat(y2)
        writeShort(ms.coerceIn(1, 5000))
    }

    fun sendBack() = control { writeByte(C_BACK) }
    fun sendHome() = control { writeByte(C_HOME) }
    fun sendRecents() = control { writeByte(C_RECENTS) }

    // ---------------------------------------------------------------- sharer side

    /** The user picked what to share and the system's screen-capture dialog said yes. */
    fun startSharing(code: Int, data: Intent, audio: Boolean, control: Boolean) {
        val st = Engine.state.value
        if (st.link !is Link.Connected || st.peerVersion < MIN_PEER_VERSION) {
            Engine.toast("The connection changed. Start sharing again.")
            return
        }
        val ok = move(setOf(SharePhase.Idle, SharePhase.Asked), ShareState(SharePhase.Preparing, audio = audio, control = control))
        if (!ok) return
        ShareService.start(Engine.appContext(), code, data, audio, control)
    }

    /** The system dialog was cancelled (or can't be shown on this device). */
    fun consentDenied() {
        if (move(setOf(SharePhase.Asked), ShareState())) sendLater { writeByte(T_DECLINE) }
    }

    /** Somebody asked us to share and we said not now. */
    fun declineAsk() {
        if (move(setOf(SharePhase.Asked), ShareState())) sendLater { writeByte(T_DECLINE) }
    }

    /** Called by ShareService once it holds the screen-capture permission. Tells the other phone. */
    fun projectionReady(cap: Capture) {
        val st = _state.value
        if (st.phase != SharePhase.Preparing) {
            cap.stop()
            ShareService.stop(Engine.appContext())
            return
        }
        val (w, h) = cap.size()
        val sound = st.audio && cap.audioPossible
        val remote = st.control && RemoteControlService.available.value
        val next = ShareState(SharePhase.Offering, w, h, sound, remote)
        if (!move(setOf(SharePhase.Preparing), next)) {
            cap.stop()
            return
        }
        capture = cap
        val flags = (if (sound) 1 else 0) or (if (remote) 2 else 0)
        val sent = Engine.sendFrame {
            writeByte(T_OFFER)
            writeShort(w)
            writeShort(h)
            writeByte(flags)
        }
        if (!sent) {
            cleanupSharer()
            return
        }
        val r = Runnable {
            if (phase() == SharePhase.Offering) {
                Engine.toast("${other()} didn't answer")
                stopSharing()
            }
        }
        offerTimeout = r
        main.postDelayed(r, OFFER_TIMEOUT_MS)
    }

    /** Capture could not start, or died on its own. */
    fun captureFailed(message: String) {
        val p = phase()
        if (p == SharePhase.Preparing || p == SharePhase.Offering || p == SharePhase.Sharing) {
            Engine.toast(message)
            stopSharing()
        }
    }

    /** The user (or the system's own "stop sharing" chip) ended the share. */
    fun stopSharing() {
        val p = phase()
        if (p != SharePhase.Preparing && p != SharePhase.Offering && p != SharePhase.Sharing) return
        cleanupSharer()
        sendLater { writeByte(T_STOP) }
    }

    /** Called when ShareService goes away for any reason. */
    fun serviceGone() {
        val p = phase()
        if (p == SharePhase.Preparing || p == SharePhase.Offering || p == SharePhase.Sharing) stopSharing()
    }

    private fun cleanupSharer() {
        synchronized(lock) { _state.value = ShareState() }
        offerTimeout?.let { main.removeCallbacks(it) }
        offerTimeout = null
        val c = capture
        capture = null
        c?.stop()
        ShareService.stop(Engine.appContext())
    }

    // ---------------------------------------------------------------- link events

    /** The Bluetooth link ended (or the app is closing): drop everything without trying to talk to the other phone. */
    fun linkLost() {
        val p = phase()
        if (p == SharePhase.Idle) return
        if (p == SharePhase.Preparing || p == SharePhase.Offering || p == SharePhase.Sharing) {
            cleanupSharer()
        } else {
            if (p == SharePhase.Watching) ScreenViewer.stop()
            synchronized(lock) { _state.value = ShareState() }
        }
    }

    // ---------------------------------------------------------------- sending video and sound (called from capture threads)

    fun sendConfig(w: Int, h: Int, data: ByteArray): Boolean = Engine.sendFrame {
        writeByte(T_CONFIG)
        writeShort(w)
        writeShort(h)
        writeInt(data.size)
        write(data)
    }

    fun sendVideo(key: Boolean, data: ByteArray): Boolean = Engine.sendFrame {
        writeByte(T_FRAME)
        writeByte(if (key) 1 else 0)
        writeInt(data.size)
        write(data)
    }

    fun sendAudio(block: ByteArray, len: Int): Boolean = Engine.sendFrame {
        writeByte(T_AUDIO)
        writeShort(len)
        write(block, 0, len)
    }

    // ---------------------------------------------------------------- reading frames (called from Engine's read loop)

    /**
     * Handles one incoming share frame. Returns false if [t] isn't a share frame.
     * Whatever the current state, the whole payload is always read, so the stream never gets out of step.
     */
    fun read(t: Int, inp: DataInputStream): Boolean {
        when (t) {
            T_OFFER -> {
                val w = inp.readUnsignedShort()
                val h = inp.readUnsignedShort()
                val flags = inp.readUnsignedByte()
                onOffer(w, h, flags)
            }
            T_ASK -> onAsk()
            T_ACCEPT -> onAccept()
            T_DECLINE -> onDecline()
            T_STOP -> onStop()
            T_CONFIG -> {
                val w = inp.readUnsignedShort()
                val h = inp.readUnsignedShort()
                val len = inp.readInt()
                if (len < 0 || len > MAX_CONFIG) throw IOException("bad video config")
                val b = ByteArray(len)
                inp.readFully(b)
                onConfig(w, h, b)
            }
            T_FRAME -> {
                val key = inp.readUnsignedByte() and 1 != 0
                val len = inp.readInt()
                if (len < 0 || len > MAX_FRAME) throw IOException("bad video frame")
                val b = ByteArray(len)
                inp.readFully(b)
                if (phase() == SharePhase.Watching) ScreenViewer.onFrame(b, key)
            }
            T_AUDIO -> {
                val len = inp.readUnsignedShort()
                if (len > Adpcm.BLOCK_BYTES) throw IOException("bad audio block")
                val b = ByteArray(len)
                inp.readFully(b)
                if (phase() == SharePhase.Watching && _state.value.audio) ScreenViewer.onAudio(b, len)
            }
            T_KEYREQ -> if (phase() == SharePhase.Sharing) capture?.requestKeyFrame()
            T_CTL -> onControl(inp)
            else -> return false
        }
        return true
    }

    private fun onOffer(w: Int, h: Int, flags: Int) {
        val next = ShareState(SharePhase.Incoming, w, h, audio = flags and 1 != 0, control = flags and 2 != 0)
        if (move(setOf(SharePhase.Idle, SharePhase.Asking), next)) {
            alertIfHidden("wants to share their screen")
        } else {
            sendLater { writeByte(T_DECLINE) }
        }
    }

    private fun onAsk() {
        if (move(setOf(SharePhase.Idle), ShareState(SharePhase.Asked))) {
            alertIfHidden("wants to see your screen")
        } else {
            sendLater { writeByte(T_DECLINE) }
        }
    }

    private fun onAccept() {
        val cur = _state.value
        if (!move(setOf(SharePhase.Offering), cur.copy(phase = SharePhase.Sharing))) return
        offerTimeout?.let { main.removeCallbacks(it) }
        offerTimeout = null
        capture?.start()
    }

    private fun onDecline() {
        when (phase()) {
            SharePhase.Offering, SharePhase.Preparing -> {
                Engine.toast("${other()} declined")
                cleanupSharer()
            }
            SharePhase.Asking -> {
                Engine.toast("${other()} said not now")
                synchronized(lock) { _state.value = ShareState() }
            }
            else -> {}
        }
    }

    private fun onStop() {
        when (phase()) {
            SharePhase.Sharing -> {
                Engine.toast("${other()} stopped watching")
                cleanupSharer()
            }
            SharePhase.Offering, SharePhase.Preparing -> cleanupSharer()
            SharePhase.Watching -> {
                ScreenViewer.stop()
                synchronized(lock) { _state.value = ShareState() }
                Engine.toast("${other()} stopped sharing")
            }
            SharePhase.Incoming, SharePhase.Asked -> synchronized(lock) { _state.value = ShareState() }
            else -> {}
        }
    }

    private fun onConfig(w: Int, h: Int, data: ByteArray) {
        if (phase() != SharePhase.Watching) return
        synchronized(lock) {
            val cur = _state.value
            if (cur.phase == SharePhase.Watching) _state.value = cur.copy(width = w, height = h)
        }
        ScreenViewer.onConfig(w, h, data)
    }

    private fun onControl(inp: DataInputStream) {
        val kind = inp.readUnsignedByte()
        var x1 = 0f
        var y1 = 0f
        var x2 = 0f
        var y2 = 0f
        var ms = 0
        when (kind) {
            C_TAP, C_LONG -> {
                x1 = inp.readFloat()
                y1 = inp.readFloat()
            }
            C_SWIPE -> {
                x1 = inp.readFloat()
                y1 = inp.readFloat()
                x2 = inp.readFloat()
                y2 = inp.readFloat()
                ms = inp.readUnsignedShort()
            }
            C_BACK, C_HOME, C_RECENTS -> {}
            else -> throw IOException("bad control frame")
        }
        // Only while we are sharing AND the person sharing agreed to being controlled.
        val st = _state.value
        if (st.phase != SharePhase.Sharing || !st.control) return
        val rc = RemoteControlService.instance ?: return
        when (kind) {
            C_TAP -> rc.tap(x1, y1)
            C_LONG -> rc.longPress(x1, y1)
            C_SWIPE -> rc.swipe(x1, y1, x2, y2, ms)
            C_BACK -> rc.back()
            C_HOME -> rc.home()
            C_RECENTS -> rc.recents()
        }
    }
}

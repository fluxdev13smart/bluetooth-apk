package com.example.btchat.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.btchat.RemoteControlService
import com.example.btchat.core.Engine
import com.example.btchat.core.Link
import com.example.btchat.core.ScreenShare
import com.example.btchat.core.ScreenViewer
import com.example.btchat.core.SharePhase
import com.example.btchat.core.ShareState

/**
 * Everything on screen for sharing: the "share my screen" sheet, the prompts when the other phone
 * offers or asks, and the full-screen viewer. Drawn above all other screens, so it works the same
 * in the chat, on the home screen and in car mode.
 */
@Composable
fun ShareLayer(act: Actions) {
    val sh by ScreenShare.state.collectAsState()
    val eng by Engine.state.collectAsState()
    val connected = eng.link is Link.Connected
    val peer = (eng.link as? Link.Connected)?.peer?.name ?: "the other phone"

    LaunchedEffect(connected) { if (!connected) Nav.shareSheet = false }
    // An offer, a share in progress or a viewer on screen replaces the sheet; don't let it pop back up afterwards.
    LaunchedEffect(sh.phase) {
        if (sh.phase != SharePhase.Idle && sh.phase != SharePhase.Asked) Nav.shareSheet = false
    }

    val canOpenSheet = Nav.shareSheet && connected && (sh.phase == SharePhase.Idle || sh.phase == SharePhase.Asked)
    when {
        sh.phase == SharePhase.Watching -> ViewerScreen(sh, peer)
        sh.phase == SharePhase.Incoming -> IncomingCard(sh, peer)
        canOpenSheet -> ShareSheet(peer, act)
        sh.phase == SharePhase.Asked -> AskedCard(peer)
    }
}

// ------------------------------------------------------------------ prompts

@Composable
private fun Dim(onDismiss: (() -> Unit)?, content: @Composable () -> Unit) {
    val none = remember { MutableInteractionSource() }
    val none2 = remember { MutableInteractionSource() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable(interactionSource = none, indication = null) { onDismiss?.invoke() },
        contentAlignment = Alignment.BottomCenter
    ) {
        Box(
            Modifier
                .navigationBarsPadding()
                .padding(12.dp)
                .clickable(interactionSource = none2, indication = null) { }
        ) { content() }
    }
}

@Composable
private fun IncomingCard(sh: ShareState, peer: String) {
    val view = LocalView.current
    Dim(onDismiss = null) {
        Group {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BtText("$peer wants to share their screen", Ty.title)
                val extras = buildList {
                    if (sh.audio) add("with sound")
                    if (sh.control) add("and lets you control it")
                }
                BtText(
                    "You'll watch it live over Bluetooth" + (if (extras.isEmpty()) "" else ", " + extras.joinToString(" ")) +
                        ". The picture is small and a little delayed.",
                    Ty.body, P.text2
                )
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Pill("Decline", { view.hapticNo(); ScreenShare.declineIncoming() }, Modifier.weight(1f), filled = false, height = 46.dp)
                    Pill("Watch", { ScreenShare.acceptIncoming() }, Modifier.weight(1f), height = 46.dp)
                }
            }
        }
    }
}

@Composable
private fun AskedCard(peer: String) {
    val view = LocalView.current
    Dim(onDismiss = null) {
        Group {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BtText("$peer wants to see your screen", Ty.title)
                BtText("You choose what to allow before anything is shared.", Ty.body, P.text2)
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Pill("Not now", { view.hapticNo(); ScreenShare.declineAsk() }, Modifier.weight(1f), filled = false, height = 46.dp)
                    Pill("Share…", { Nav.shareSheet = true }, Modifier.weight(1f), height = 46.dp)
                }
            }
        }
    }
}

@Composable
private fun OptionRow(title: String, sub: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            BtText(title, Ty.bodyB)
            BtText(sub, Ty.small, P.text2)
        }
        Toggle(on, onChange)
    }
}

@Composable
private fun ShareSheet(peer: String, act: Actions) {
    var sound by rememberSaveable { mutableStateOf(true) }
    var control by rememberSaveable { mutableStateOf(false) }
    val remoteReady by RemoteControlService.available.collectAsState()
    Dim(onDismiss = { Nav.shareSheet = false }) {
        Group {
            Column(
                Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BtText("Share your screen with $peer", Ty.title)
                BtText(
                    "$peer will see everything on your screen, including notifications, until you stop. " +
                        "You can stop any time from the notification.",
                    Ty.body, P.text2, Modifier.padding(bottom = 6.dp)
                )
                OptionRow("Share sound", "What your phone plays, in lower quality. Some apps block this.", sound) { sound = it }
                OptionRow("Let $peer control my screen", "They can tap, swipe, and press Back, Home and Recents.", control) { control = it }
                if (control && !remoteReady) {
                    BtText(
                        "Remote control needs “BT Chat remote control” turned on in Accessibility settings. " +
                            "If Android says it is a restricted setting, open BT Chat's App info, tap ⋮, and choose Allow restricted settings.",
                        Ty.small, P.text2, Modifier.padding(vertical = 4.dp)
                    )
                    Pill("Open Accessibility settings", act.openAccessibility, Modifier.fillMaxWidth(), filled = false, height = 44.dp)
                }
                if (control && remoteReady) {
                    BtText("Remote control is ready.", Ty.small, P.ok, Modifier.padding(vertical = 4.dp))
                }
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Pill("Cancel", { Nav.shareSheet = false }, Modifier.weight(1f), filled = false, height = 46.dp)
                    Pill(
                        "Start sharing",
                        {
                            Nav.shareSheet = false
                            act.shareScreen(sound, control && remoteReady)
                        },
                        Modifier.weight(1f), height = 46.dp
                    )
                }
                if (control && !remoteReady) {
                    BtText("Without that setting, sharing starts with control off.", Ty.small, P.text3)
                }
            }
        }
    }
}

// ------------------------------------------------------------------ viewer

@Composable
private fun ViewerScreen(sh: ShareState, peer: String) {
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    BackHandler { ScreenShare.stopWatching() }

    var control by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(ScreenViewer.muted) }
    val ratio = if (sh.width > 0 && sh.height > 0) sh.width.toFloat() / sh.height else 9f / 20f

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val boxRatio = maxWidth / maxHeight
            val vw = if (ratio > boxRatio) maxWidth else maxHeight * ratio
            val vh = if (ratio > boxRatio) maxWidth / ratio else maxHeight
            Box(Modifier.size(vw, vh)) {
                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) = ScreenViewer.attach(h.surface)
                                override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {}
                                override fun surfaceDestroyed(h: SurfaceHolder) = ScreenViewer.detach()
                            })
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                if (control) {
                    // Sits on top of the picture and turns touches into commands for the other phone.
                    Box(Modifier.fillMaxSize().pointerInput(Unit) { remoteGestures() })
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Pill("Stop", { ScreenShare.stopWatching() }, danger = true, height = 40.dp)
            Box(Modifier.weight(1f))
            if (sh.audio) {
                Pill(
                    if (muted) "Sound off" else "Sound on",
                    { muted = !muted; ScreenViewer.muted = muted },
                    filled = false, height = 40.dp
                )
            }
            if (sh.control) {
                Pill(
                    if (control) "Control on" else "Control off",
                    { control = !control },
                    filled = control, height = 40.dp
                )
            }
        }
        if (control) {
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Pill("Back", { ScreenShare.sendBack() }, Modifier.weight(1f), filled = false, height = 44.dp)
                Pill("Home", { ScreenShare.sendHome() }, Modifier.weight(1f), filled = false, height = 44.dp)
                Pill("Recents", { ScreenShare.sendRecents() }, Modifier.weight(1f), filled = false, height = 44.dp)
            }
        }
    }
}

/**
 * Turns one finger on the picture into one command: a tap, a long press, or a swipe.
 * Positions are sent as fractions of the picture, so they land in the right place on any screen size.
 */
private suspend fun PointerInputScope.remoteGestures() {
    val slop = viewConfiguration.touchSlop * 2f
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val start = down.position
        val t0 = down.uptimeMillis
        var last = start
        var lastT = t0
        var moved = false
        var finished = false
        while (!finished) {
            val ev = awaitPointerEvent()
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            last = ch.position
            lastT = ch.uptimeMillis
            if ((last - start).getDistance() > slop) moved = true
            ch.consume()
            if (!ch.pressed) finished = true
        }
        val w = size.width.toFloat().coerceAtLeast(1f)
        val h = size.height.toFloat().coerceAtLeast(1f)
        fun fx(o: Offset) = (o.x / w).coerceIn(0f, 1f)
        fun fy(o: Offset) = (o.y / h).coerceIn(0f, 1f)
        val dt = lastT - t0
        if (!moved) {
            if (dt >= 500) ScreenShare.sendLongPress(fx(start), fy(start)) else ScreenShare.sendTap(fx(start), fy(start))
        } else {
            ScreenShare.sendSwipe(fx(start), fy(start), fx(last), fy(last), dt.toInt())
        }
    }
}

package com.vpsdeck.controller.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DesktopAccessDisabled
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors
import kotlin.math.roundToInt

@Composable
fun DesktopTab(session: HostSession) {
    val context = LocalContext.current
    val status by session.desktopClient.status.collectAsState()
    val frameState by session.desktopClient.frameState.collectAsState()

    var maxRes by remember { mutableIntStateOf(720) }
    var targetFps by remember { mutableIntStateOf(12) }
    var enableXvfb by remember { mutableStateOf(false) }

    var zoom by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var showKeyDialog by remember { mutableStateOf(false) }
    var keyInput by remember { mutableStateOf("") }
    var toastMsg by remember { mutableStateOf<String?>(null) }

    // On-demand lifecycle: start capture on enter, stop immediately on exit (0% Host CPU)
    DisposableEffect(session.sessionKey, maxRes, targetFps, enableXvfb) {
        val maxW = when (maxRes) {
            540 -> 960
            1080 -> 1920
            else -> 1280
        }
        session.desktopClient.start(
            maxWidth = maxW,
            maxHeight = maxRes,
            fps = targetFps,
            quality = 62,
            enableXvfb = enableXvfb
        )
        onDispose {
            session.desktopClient.stop()
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(VpsColors.Background)) {
        // Adaptive desktop toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            listOf(540, 720, 1080).forEach { res ->
                val sel = maxRes == res
                Text(
                    text = "${res}p",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp,
                    color = if (sel) VpsColors.Emerald else VpsColors.TextSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (sel) VpsColors.EmeraldDim else VpsColors.SurfaceElevated)
                        .border(1.dp, if (sel) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(4.dp))
                        .clickable { maxRes = res }
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
            Text(
                text = "${targetFps}fps",
                fontFamily = JetBrainsMonoFamily,
                fontSize = 10.sp,
                color = VpsColors.Cyan,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(VpsColors.SurfaceElevated)
                    .border(1.dp, VpsColors.Border, RoundedCornerShape(4.dp))
                    .clickable {
                        targetFps = when (targetFps) {
                            8 -> 12
                            12 -> 20
                            else -> 8
                        }
                    }
                    .padding(horizontal = 7.dp, vertical = 3.dp)
            )
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    if (clip.isNotEmpty()) {
                        session.sendClipboard(clip)
                        toastMsg = "Clipboard dikirim ke Host (${clip.length} char)"
                    } else {
                        toastMsg = "Clipboard HP kosong"
                    }
                },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.Outlined.ContentPaste, contentDescription = "Sync Clipboard", tint = VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = { showKeyDialog = true }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Keyboard, contentDescription = "Send Text", tint = VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
            IconButton(
                onClick = {
                    zoom = 1f; panX = 0f; panY = 0f
                    session.desktopClient.start(if (maxRes == 540) 960 else if (maxRes == 1080) 1920 else 1280, maxRes, targetFps, 62, enableXvfb)
                },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Reconnect", tint = VpsColors.TextSecondary, modifier = Modifier.size(17.dp))
            }
        }
        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        toastMsg?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VpsColors.SurfaceElevated)
                    .clickable { toastMsg = null }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(msg, fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = VpsColors.Emerald)
            }
        }

        val bmp = frameState.bitmap
        if (!status.available && bmp == null) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(VpsColors.Surface)
                        .border(1.dp, VpsColors.Border, RoundedCornerShape(8.dp))
                        .padding(18.dp)
                ) {
                    Icon(Icons.Outlined.DesktopAccessDisabled, null, tint = VpsColors.Amber, modifier = Modifier.size(32.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (status.headless) "Linux VPS Headless (0% CPU)" else "Desktop Belum Tersedia",
                        color = VpsColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(status.message, color = VpsColors.TextSecondary, fontSize = 12.sp)
                    if (status.headless && !enableXvfb) {
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = { enableXvfb = true },
                            colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                            shape = RoundedCornerShape(6.dp)
                        ) { Text("Aktifkan Virtual Display (Xvfb)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        } else if (bmp != null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(VpsColors.Background)
                    .pointerInput(frameState.screenW, frameState.screenH) {
                        detectTransformGestures { _, pan, gestureZoom, _ ->
                            val newZoom = (zoom * gestureZoom).coerceIn(1f, 4f)
                            zoom = newZoom
                            if (newZoom > 1f) {
                                panX += pan.x
                                panY += pan.y
                            } else {
                                panX = 0f; panY = 0f
                            }
                        }
                    }
                    .pointerInput(frameState.screenW, frameState.screenH, zoom, panX, panY) {
                        detectTapGestures(
                            onTap = { offset ->
                                val hostW = status.width.takeIf { it > 0 } ?: frameState.screenW
                                val hostH = status.height.takeIf { it > 0 } ?: frameState.screenH
                                val rx = (((offset.x - panX) / (size.width * zoom)) * hostW).roundToInt().coerceIn(0, hostW)
                                val ry = (((offset.y - panY) / (size.height * zoom)) * hostH).roundToInt().coerceIn(0, hostH)
                                session.desktopClient.sendMouse("click", 0, rx, ry)
                            },
                            onLongPress = { offset ->
                                val hostW = status.width.takeIf { it > 0 } ?: frameState.screenW
                                val hostH = status.height.takeIf { it > 0 } ?: frameState.screenH
                                val rx = (((offset.x - panX) / (size.width * zoom)) * hostW).roundToInt().coerceIn(0, hostW)
                                val ry = (((offset.y - panY) / (size.height * zoom)) * hostH).roundToInt().coerceIn(0, hostH)
                                session.desktopClient.sendMouse("click", 2, rx, ry)
                            }
                        )
                    }
            ) {
                // Reading frameSeq triggers recomposition only when a dirty-rect frame actually arrives
                val _seq = frameState.frameSeq
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val drawW = (size.width * zoom).roundToInt()
                    val drawH = (size.height * zoom).roundToInt()
                    drawImage(
                        image = bmp.asImageBitmap(),
                        dstOffset = IntOffset(panX.roundToInt(), panY.roundToInt()),
                        dstSize = IntSize(drawW, drawH)
                    )
                }
                Text(
                    text = "${status.backend.uppercase()} • ${frameState.screenW}x${frameState.screenH} • #$_seq",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    color = VpsColors.Emerald,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .background(VpsColors.Background.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }

    if (showKeyDialog) {
        AlertDialog(
            onDismissRequest = { showKeyDialog = false },
            containerColor = VpsColors.Surface,
            title = { Text("Kirim Teks ke Host", color = VpsColors.TextPrimary, fontSize = 15.sp) },
            text = {
                OutlinedTextField(
                    keyInput, { keyInput = it },
                    label = { Text("Teks / input keyboard") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = VpsColors.Emerald,
                        unfocusedBorderColor = VpsColors.Border,
                        focusedTextColor = VpsColors.TextPrimary,
                        unfocusedTextColor = VpsColors.TextPrimary
                    )
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = VpsColors.Emerald, contentColor = VpsColors.Background),
                    onClick = {
                        if (keyInput.isNotEmpty()) session.desktopClient.sendKey("text", keyInput)
                        keyInput = ""
                        showKeyDialog = false
                    }
                ) { Text("Kirim") }
            },
            dismissButton = { OutlinedButton(onClick = { showKeyDialog = false }) { Text("Batal", color = VpsColors.TextSecondary) } }
        )
    }
}

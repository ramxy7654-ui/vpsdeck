package com.vpsdeck.controller.ui

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import com.vpsdeck.controller.core.session.HostSession
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors

@Composable
fun TerminalTab(session: HostSession) {
    val context = LocalContext.current
    val invalidateTick by session.terminalInvalidate.collectAsState()
    var ctrlArmed by remember { mutableStateOf(false) }
    var altArmed by remember { mutableStateOf(false) }
    var terminalViewRef by remember { mutableStateOf<TerminalView?>(null) }

    val sendBytes: (ByteArray) -> Unit = remember(session) {
        { raw ->
            val out = if (ctrlArmed && raw.size == 1) {
                val c = raw[0].toInt() and 0xFF
                ctrlArmed = false
                if (c in 'a'.code..'z'.code) byteArrayOf((c - 'a'.code + 1).toByte())
                else if (c in 'A'.code..'Z'.code) byteArrayOf((c - 'A'.code + 1).toByte())
                else raw
            } else if (altArmed) {
                altArmed = false
                byteArrayOf(0x1B) + raw
            } else raw
            session.sendPtyInput(out)
        }
    }

    LaunchedEffect(invalidateTick) {
        terminalViewRef?.onScreenUpdated()
    }

    Column(modifier = Modifier.fillMaxSize().background(VpsColors.Background)) {
        // Real Termux TerminalView
        AndroidView(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(VpsColors.Background),
            factory = { ctx ->
                TerminalView(ctx, null).apply {
                    setBackgroundColor(android.graphics.Color.parseColor("#0B0E14"))
                    setTextSize(26)
                    keepScreenOn = false
                    isFocusable = true
                    isFocusableInTouchMode = true
                    mEmulator = session.terminalEmulator

                    setTerminalViewClient(object : TerminalViewClient {
                        override fun onScale(scale: Float): Float = scale.coerceIn(0.6f, 2.0f)

                        override fun onSingleTapUp(e: MotionEvent?) {
                            requestFocus()
                            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                            imm.showSoftInput(this@apply, InputMethodManager.SHOW_IMPLICIT)
                        }

                        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
                        override fun shouldEnforceCharBasedInput(): Boolean = true
                        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
                        override fun isTerminalViewSelected(): Boolean = true
                        override fun copyModeChanged(copyMode: Boolean) {}

                        override fun onKeyDown(keyCode: Int, e: KeyEvent?, sessionObj: TerminalSession?): Boolean {
                            if (e == null) return false
                            when (keyCode) {
                                KeyEvent.KEYCODE_DEL -> {
                                    sendBytes(byteArrayOf(0x7F))
                                    return true
                                }
                                KeyEvent.KEYCODE_ENTER -> {
                                    sendBytes(byteArrayOf(0x0D))
                                    return true
                                }
                                KeyEvent.KEYCODE_TAB -> {
                                    sendBytes(byteArrayOf(0x09))
                                    return true
                                }
                                KeyEvent.KEYCODE_ESCAPE -> {
                                    sendBytes(byteArrayOf(0x1B))
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_UP -> { sendBytes("\u001B[A".toByteArray()); return true }
                                KeyEvent.KEYCODE_DPAD_DOWN -> { sendBytes("\u001B[B".toByteArray()); return true }
                                KeyEvent.KEYCODE_DPAD_RIGHT -> { sendBytes("\u001B[C".toByteArray()); return true }
                                KeyEvent.KEYCODE_DPAD_LEFT -> { sendBytes("\u001B[D".toByteArray()); return true }
                            }
                            return false
                        }

                        override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
                        override fun onLongPress(event: MotionEvent?): Boolean = false
                        override fun readControlKey(): Boolean = ctrlArmed
                        override fun readAltKey(): Boolean = altArmed
                        override fun readShiftKey(): Boolean = false
                        override fun readFnKey(): Boolean = false

                        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, sessionObj: TerminalSession?): Boolean {
                            val bytes = if (ctrlDown || ctrlArmed) {
                                ctrlArmed = false
                                if (codePoint in 'a'.code..'z'.code) byteArrayOf((codePoint - 'a'.code + 1).toByte())
                                else if (codePoint in 'A'.code..'Z'.code) byteArrayOf((codePoint - 'A'.code + 1).toByte())
                                else String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
                            } else {
                                String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
                            }
                            sendBytes(bytes)
                            return true
                        }

                        override fun onEmulatorSet() {
                            session.resizePty(mEmulator?.mColumns ?: 80, mEmulator?.mRows ?: 24)
                        }

                        override fun logError(tag: String?, message: String?) {}
                        override fun logWarn(tag: String?, message: String?) {}
                        override fun logInfo(tag: String?, message: String?) {}
                        override fun logDebug(tag: String?, message: String?) {}
                        override fun logVerbose(tag: String?, message: String?) {}
                        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
                        override fun logStackTrace(tag: String?, e: Exception?) {}
                    })

                    addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                        val w = right - left
                        val h = bottom - top
                        if (w > 0 && h > 0) {
                            updateSize()
                            val em = mEmulator
                            if (em != null) {
                                session.resizePty(em.mColumns, em.mRows)
                            }
                        }
                    }

                    terminalViewRef = this
                }
            }
        )

        HorizontalDivider(thickness = 1.dp, color = VpsColors.Border)

        // Compact one-hand extra keys toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(VpsColors.Surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExtraKey("ESC", false) { sendBytes(byteArrayOf(0x1B)) }
            ExtraKey("TAB", false) { sendBytes(byteArrayOf(0x09)) }
            ExtraKey("CTRL", ctrlArmed) { ctrlArmed = !ctrlArmed }
            ExtraKey("ALT", altArmed) { altArmed = !altArmed }
            ExtraKey("←", false) { sendBytes("\u001B[D".toByteArray()) }
            ExtraKey("↓", false) { sendBytes("\u001B[B".toByteArray()) }
            ExtraKey("↑", false) { sendBytes("\u001B[A".toByteArray()) }
            ExtraKey("→", false) { sendBytes("\u001B[C".toByteArray()) }
            ExtraKey("|", false) { sendBytes("|".toByteArray()) }
            ExtraKey("/", false) { sendBytes("/".toByteArray()) }
            ExtraKey("~", false) { sendBytes("~".toByteArray()) }
            ExtraKey("-", false) { sendBytes("-".toByteArray()) }
            ExtraKey("^C", false) { session.sendPtySignal("INT") }
        }
    }
}

@Composable
private fun ExtraKey(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(if (active) VpsColors.EmeraldDim else VpsColors.SurfaceElevated)
            .border(1.dp, if (active) VpsColors.Emerald else VpsColors.Border, RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = JetBrainsMonoFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (active) VpsColors.Emerald else VpsColors.TextPrimary
        )
    }
}

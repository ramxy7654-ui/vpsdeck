package com.vpsdeck.controller.ui

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.vpsdeck.controller.VpsDeckApp
import com.vpsdeck.controller.ui.theme.JetBrainsMonoFamily
import com.vpsdeck.controller.ui.theme.VpsColors

@Composable
fun AppLockScreen(
    activity: FragmentActivity,
    onUnlocked: () -> Unit
) {
    val app = VpsDeckApp.instance
    val isSetupMode = remember { !app.hasAppPin() }
    var stage by remember { mutableStateOf(if (isSetupMode) "create" else "verify") }
    var firstPin by remember { mutableStateOf("") }
    var entered by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val triggerBiometric = remember(activity) {
        {
            val mgr = BiometricManager.from(activity)
            val canAuth = mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK)
            if (canAuth == BiometricManager.BIOMETRIC_SUCCESS) {
                val prompt = BiometricPrompt(
                    activity,
                    ContextCompat.getMainExecutor(activity),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            onUnlocked()
                        }
                    }
                )
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle("VPSDeck Security Lock")
                    .setSubtitle("Verifikasi identitas untuk mengakses server root")
                    .setNegativeButtonText("Gunakan PIN")
                    .build()
                prompt.authenticate(info)
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!isSetupMode && app.isBiometricEnabled()) {
            triggerBiometric()
        }
    }

    fun handleDigit(d: String) {
        if (entered.length >= 6) return
        errorMsg = null
        entered += d
        if (entered.length == 6) {
            when (stage) {
                "create" -> {
                    firstPin = entered
                    entered = ""
                    stage = "confirm"
                }
                "confirm" -> {
                    if (entered == firstPin) {
                        app.saveAppPin(entered)
                        onUnlocked()
                    } else {
                        errorMsg = "PIN tidak cocok, ulangi"
                        entered = ""
                        firstPin = ""
                        stage = "create"
                    }
                }
                else -> {
                    if (app.verifyAppPin(entered)) {
                        onUnlocked()
                    } else {
                        errorMsg = "PIN salah"
                        entered = ""
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(VpsColors.Background)
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(VpsColors.Surface)
                .border(1.dp, VpsColors.Border, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Outlined.Lock, contentDescription = null, tint = VpsColors.Emerald, modifier = Modifier.size(26.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = when (stage) {
                "create" -> "Buat PIN Keamanan"
                "confirm" -> "Konfirmasi PIN"
                else -> "VPSDeck Terkunci"
            },
            color = VpsColors.TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when (stage) {
                "create" -> "Lindungi akses root ke seluruh host (6 digit)"
                "confirm" -> "Masukkan ulang 6 digit PIN Anda"
                else -> "Masukkan PIN atau gunakan biometrik"
            },
            color = VpsColors.TextSecondary,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(24.dp))

        // PIN dots
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(6) { idx ->
                val filled = idx < entered.length
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(if (filled) VpsColors.Emerald else VpsColors.Surface)
                        .border(1.dp, if (filled) VpsColors.Emerald else VpsColors.Border, CircleShape)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(modifier = Modifier.height(18.dp)) {
            errorMsg?.let { Text(it, color = VpsColors.Rose, fontSize = 12.sp) }
        }
        Spacer(Modifier.height(18.dp))

        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("bio", "0", "del")
        )
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    row.forEach { key ->
                        when (key) {
                            "bio" -> {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(CircleShape)
                                        .clickable(enabled = !isSetupMode) { triggerBiometric() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (!isSetupMode) {
                                        Icon(
                                            Icons.Outlined.Fingerprint,
                                            contentDescription = "Biometric",
                                            tint = VpsColors.Emerald,
                                            modifier = Modifier.size(28.dp)
                                        )
                                    }
                                }
                            }
                            "del" -> {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            if (entered.isNotEmpty()) entered = entered.dropLast(1)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.Backspace,
                                        contentDescription = "Delete",
                                        tint = VpsColors.TextSecondary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(CircleShape)
                                        .background(VpsColors.Surface)
                                        .border(1.dp, VpsColors.Border, CircleShape)
                                        .clickable { handleDigit(key) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = key,
                                        fontFamily = JetBrainsMonoFamily,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = VpsColors.TextPrimary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

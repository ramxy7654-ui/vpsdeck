package com.vpsdeck.controller.ui

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.vpsdeck.controller.R
import com.vpsdeck.controller.VpsDeckApp
import com.vpsdeck.controller.ui.theme.InterFamily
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
            val canAuth = mgr.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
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
                    .setTitle("VPSDeck Security Vault")
                    .setSubtitle("Verifikasi identitas untuk membuka akses root")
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
                        errorMsg = "PIN tidak cocok, silakan ulangi"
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
            .padding(horizontal = 28.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Minimal Lucide shield badge
        Box(
            modifier = Modifier
                .size(58.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(VpsColors.Surface)
                .border(1.dp, VpsColors.Border, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_lucide_shield_check),
                contentDescription = null,
                tint = VpsColors.Emerald,
                modifier = Modifier.size(26.dp)
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = when (stage) {
                "create" -> "Buat PIN Vault"
                "confirm" -> "Konfirmasi PIN"
                else -> "VPSDeck Vault"
            },
            fontFamily = InterFamily,
            color = VpsColors.TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.3).sp
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when (stage) {
                "create" -> "Lindungi kredensial SSH & akses root dengan 6 digit PIN"
                "confirm" -> "Masukkan ulang 6 digit PIN untuk konfirmasi"
                else -> "Masukkan 6 digit PIN atau gunakan sidik jari"
            },
            fontFamily = InterFamily,
            color = VpsColors.TextSecondary,
            fontSize = 12.5.sp
        )
        Spacer(Modifier.height(28.dp))

        // Rounded indicator segments (modern utility aesthetic)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            repeat(6) { idx ->
                val filled = idx < entered.length
                val bg by animateColorAsState(
                    targetValue = if (filled) VpsColors.Emerald else VpsColors.Surface,
                    label = "pinSeg"
                )
                val bd by animateColorAsState(
                    targetValue = if (filled) VpsColors.Emerald else VpsColors.Border,
                    label = "pinBd"
                )
                Box(
                    modifier = Modifier
                        .width(26.dp)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(bg)
                        .border(1.dp, bd, RoundedCornerShape(3.dp))
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Box(modifier = Modifier.height(18.dp), contentAlignment = Alignment.Center) {
            errorMsg?.let {
                Text(it, color = VpsColors.Rose, fontSize = 12.sp, fontFamily = InterFamily)
            }
        }
        Spacer(Modifier.height(20.dp))

        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("bio", "0", "del")
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
        ) {
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    row.forEach { key ->
                        when (key) {
                            "bio" -> {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(58.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (!isSetupMode) VpsColors.EmeraldSoft else VpsColors.Background)
                                        .border(
                                            1.dp,
                                            if (!isSetupMode) VpsColors.Emerald.copy(alpha = 0.35f) else VpsColors.Background,
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable(enabled = !isSetupMode) { triggerBiometric() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (!isSetupMode) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_lucide_fingerprint),
                                            contentDescription = "Biometric",
                                            tint = VpsColors.Emerald,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                }
                            }
                            "del" -> {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(58.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { if (entered.isNotEmpty()) entered = entered.dropLast(1) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_lucide_delete),
                                        contentDescription = "Delete",
                                        tint = VpsColors.TextSecondary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(58.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(VpsColors.Surface)
                                        .border(1.dp, VpsColors.Border, RoundedCornerShape(14.dp))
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
        Spacer(Modifier.height(22.dp))
        Text(
            text = "Hardware-backed Android Keystore • E2EE X25519",
            fontFamily = JetBrainsMonoFamily,
            fontSize = 10.sp,
            color = VpsColors.TextMuted
        )
    }
}

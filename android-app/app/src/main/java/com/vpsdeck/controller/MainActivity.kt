package com.vpsdeck.controller

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import com.vpsdeck.controller.service.RemoteSessionService
import com.vpsdeck.controller.ui.AppLockScreen
import com.vpsdeck.controller.ui.HostsScreen
import com.vpsdeck.controller.ui.SessionScreen
import com.vpsdeck.controller.ui.theme.VPSDeckTheme

class MainActivity : FragmentActivity() {

    private var sessionService by mutableStateOf<RemoteSessionService?>(null)
    private var bound = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            sessionService = (service as RemoteSessionService.LocalBinder).service()
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sessionService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        RemoteSessionService.start(this)
        bindService(
            Intent(this, RemoteSessionService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )

        setContent {
            VPSDeckTheme {
                var unlocked by remember { mutableStateOf(false) }
                var activeSessionKey by remember { mutableStateOf<String?>(null) }

                val svc = sessionService
                val sessions = if (svc != null) {
                    svc.sessions.collectAsState().value
                } else {
                    emptyList()
                }

                if (!unlocked) {
                    AppLockScreen(
                        activity = this@MainActivity,
                        onUnlocked = { unlocked = true }
                    )
                } else {
                    val active = activeSessionKey?.let { key -> sessions.firstOrNull { it.sessionKey == key } }
                    if (active != null) {
                        SessionScreen(
                            allSessions = sessions,
                            activeSession = active,
                            onSelectSession = { activeSessionKey = it },
                            onDisconnect = { key ->
                                svc?.disconnect(key)
                                activeSessionKey = svc?.sessions?.value?.firstOrNull()?.sessionKey
                            },
                            onBackToHosts = { activeSessionKey = null }
                        )
                    } else {
                        HostsScreen(
                            activeSessions = sessions,
                            onConnectHost = { params ->
                                val s = svc?.connect(params)
                                activeSessionKey = s?.sessionKey
                            },
                            onOpenSession = { activeSessionKey = it }
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        super.onDestroy()
    }
}

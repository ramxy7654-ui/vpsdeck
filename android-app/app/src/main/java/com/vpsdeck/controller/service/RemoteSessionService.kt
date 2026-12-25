package com.vpsdeck.controller.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.vpsdeck.controller.MainActivity
import com.vpsdeck.controller.R
import com.vpsdeck.controller.core.session.HostConnectionParams
import com.vpsdeck.controller.core.session.HostSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Persistent Foreground Service keeping multi-device E2EE sessions and background transfers
 * alive with PARTIAL_WAKE_LOCK + WifiLock and a "Disconnect All" notification action.
 */
class RemoteSessionService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): RemoteSessionService = this@RemoteSessionService
    }

    private val binder = LocalBinder()
    private val sessionsMap = linkedMapOf<String, HostSession>()
    private val _sessions = MutableStateFlow<List<HostSession>>(emptyList())
    val sessions: StateFlow<List<HostSession>> = _sessions

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VPSDeck::SessionWakeLock").apply {
            setReferenceCounted(false)
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "VPSDeck::SessionWifiLock").apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT_ALL) {
            disconnectAll()
            return START_NOT_STICKY
        }
        promoteForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun connect(params: HostConnectionParams): HostSession {
        val key = "host-${params.hostDbId}-${params.deviceId}"
        val existing = synchronized(sessionsMap) { sessionsMap[key] }
        if (existing != null) return existing

        val session = HostSession(params)
        synchronized(sessionsMap) {
            sessionsMap[key] = session
            _sessions.value = sessionsMap.values.toList()
        }
        acquireLocks()
        promoteForeground()
        session.start()
        return session
    }

    fun getSession(sessionKey: String): HostSession? = synchronized(sessionsMap) {
        sessionsMap[sessionKey]
    }

    fun disconnect(sessionKey: String) {
        val removed = synchronized(sessionsMap) {
            val s = sessionsMap.remove(sessionKey)
            _sessions.value = sessionsMap.values.toList()
            s
        }
        removed?.disconnect()
        if (_sessions.value.isEmpty()) {
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            promoteForeground()
        }
    }

    fun disconnectAll() {
        val all = synchronized(sessionsMap) {
            val list = sessionsMap.values.toList()
            sessionsMap.clear()
            _sessions.value = emptyList()
            list
        }
        all.forEach { it.disconnect() }
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld == false) wakeLock?.acquire(60 * 60 * 1000L)
        if (wifiLock?.isHeld == false) wifiLock?.acquire()
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun promoteForeground() {
        val count = _sessions.value.size
        val notif = buildNotification(count)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun buildNotification(activeCount: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = PendingIntent.getService(
            this, 1,
            Intent(this, RemoteSessionService::class.java).apply { action = ACTION_DISCONNECT_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (activeCount == 0) "Menyiapkan sesi..." else "$activeCount sesi E2EE aktif di latar belakang"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle("VPSDeck")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Disconnect All", disconnectIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    override fun onDestroy() {
        disconnectAll()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "vpsdeck_sessions"
        const val NOTIF_ID = 4041
        const val ACTION_DISCONNECT_ALL = "com.vpsdeck.controller.ACTION_DISCONNECT_ALL"

        fun start(context: Context) {
            val intent = Intent(context, RemoteSessionService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}

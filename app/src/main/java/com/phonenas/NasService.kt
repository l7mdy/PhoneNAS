package com.phonenas

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import java.io.File

class NasService : Service() {
    companion object {
        @Volatile var running = false
        @Volatile var error = ""
    }

    private var server: NasServer? = null
    private var wl: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("nas", "Phone NAS", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "nas")
            .setContentTitle("Phone NAS is running")
            .setContentText("Tap to open")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(1, n)

        if (wl == null) {
            wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonenas:wl").also { it.acquire() }
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonenas:wifi").also { it.acquire() }
        }

        server?.stop()
        server = null
        val p = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val pw = p.getString("pass", "") ?: ""
        if (pw.isEmpty()) {
            error = "Set a password first"; running = false; stopSelf(); return START_NOT_STICKY
        }
        val dir = File(Environment.getExternalStorageDirectory(), p.getString("folder", "NAS") ?: "NAS")
        try {
            val s = NasServer(dir, p.getInt("port", 8080), "admin", pw)
            s.start()
            server = s; running = true; error = ""
        } catch (e: Exception) {
            error = e.message ?: "Could not start"; running = false
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        try { wl?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        running = false
        super.onDestroy()
    }
}

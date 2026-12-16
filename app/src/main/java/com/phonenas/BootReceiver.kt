package com.phonenas

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (c.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("auto", false)) {
            c.startForegroundService(Intent(c, NasService::class.java))
        }
    }
}

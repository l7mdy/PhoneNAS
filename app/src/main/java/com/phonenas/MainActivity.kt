package com.phonenas

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView
    private lateinit var pass: EditText
    private lateinit var port: EditText
    private lateinit var folder: EditText

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }
        fun tv(t: String, size: Float = 14f) = col.addView(TextView(this).apply { text = t; textSize = size; setPadding(0, pad / 2, 0, 0) })
        fun et(v: String, type: Int) = EditText(this).apply { setText(v); inputType = type }.also { col.addView(it) }
        fun btn(t: String, f: () -> Unit) = col.addView(Button(this).apply { text = t; setOnClickListener { f() } })

        tv("Phone NAS", 26f)
        tv("Password (user name is: admin)")
        pass = et(prefs.getString("pass", "") ?: "", InputType.TYPE_CLASS_TEXT)
        tv("Port")
        port = et(prefs.getInt("port", 8080).toString(), InputType.TYPE_CLASS_NUMBER)
        tv("Folder name (inside internal storage)")
        folder = et(prefs.getString("folder", "NAS") ?: "NAS", InputType.TYPE_CLASS_TEXT)
        btn("1. Allow storage access") { allowStorage() }
        btn("2. Disable battery optimization") { battery() }
        btn("3. Save & Start") { start() }
        btn("Stop") { stop() }
        status = TextView(this).apply { textSize = 15f; setPadding(0, pad, 0, 0); setTextIsSelectable(true) }
        col.addView(status)
        setContentView(ScrollView(this).apply { addView(col) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun later() { Handler(Looper.getMainLooper()).postDelayed({ refresh() }, 800) }

    private fun hasStorage(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun allowStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
    }

    private fun battery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already unrestricted", Toast.LENGTH_SHORT).show()
        } else {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    private fun start() {
        val p = pass.text.toString()
        if (p.length < 6) { Toast.makeText(this, "Password must be at least 6 characters", Toast.LENGTH_LONG).show(); return }
        if (!hasStorage()) { Toast.makeText(this, "Tap 'Allow storage access' first", Toast.LENGTH_LONG).show(); return }
        prefs.edit()
            .putString("pass", p)
            .putInt("port", port.text.toString().toIntOrNull() ?: 8080)
            .putString("folder", folder.text.toString().trim().ifBlank { "NAS" })
            .putBoolean("auto", true)
            .apply()
        startForegroundService(Intent(this, NasService::class.java))
        later()
    }

    private fun stop() {
        prefs.edit().putBoolean("auto", false).apply()
        stopService(Intent(this, NasService::class.java))
        later()
    }

    private fun ips(): List<String> {
        val r = ArrayList<String>()
        val e = NetworkInterface.getNetworkInterfaces() ?: return r
        for (ni in Collections.list(e)) for (a in Collections.list(ni.inetAddresses)) {
            if (a is Inet4Address && !a.isLoopbackAddress) r.add(a.hostAddress ?: continue)
        }
        return r
    }

    private fun refresh() {
        val p = prefs.getInt("port", 8080)
        val all = ips()
        val ts = all.firstOrNull { it.startsWith("100.") && (it.split(".")[1].toIntOrNull() ?: 0) in 64..127 }
        val sb = StringBuilder()
        sb.append(if (NasService.running) "RUNNING\n" else "STOPPED\n")
        if (NasService.error.isNotEmpty()) sb.append("Error: ${NasService.error}\n")
        sb.append("Storage access: ${if (hasStorage()) "OK" else "NOT granted"}\n")
        if (ts != null) sb.append("\nOpen on iPhone / Samsung (Tailscale):\nhttp://$ts:$p")
        else sb.append("\nTailscale not detected - open the Tailscale app and connect.")
        all.filter { it != ts }.forEach { sb.append("\nLAN: http://$it:$p") }
        status.text = sb.toString()
    }
}

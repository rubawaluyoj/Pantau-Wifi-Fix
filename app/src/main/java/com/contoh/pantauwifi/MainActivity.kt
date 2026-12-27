package com.contoh.pantauwifi

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.TrafficStats
import android.telephony.TelephonyManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import java.net.Inet4Address
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var lastMobileRx = TrafficStats.getMobileRxBytes()
    private var lastMobileTx = TrafficStats.getMobileTxBytes()
    private var lastMobileSample = android.os.SystemClock.elapsedRealtime()
    private var cellularOverrideNetworkType = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE
    private var telephonyCallback: TelephonyCallback? = null
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val startupPermissions = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            startupPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            startupPermissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            startupPermissions.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (startupPermissions.isNotEmpty()) requestPermissions(startupPermissions.toTypedArray(), 4)
        else startCellularDisplayInfoListener()

        val toggle = findViewById<Switch>(R.id.speedSwitch)
        toggle.isChecked = SpeedService.running
        toggle.setOnCheckedChangeListener { _, on ->
            val intent = Intent(this, SpeedService::class.java)
            if (!on) {
                stopService(intent)
                return@setOnCheckedChangeListener
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                toggle.isChecked = false
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            } else if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            askIgnoreBatteryOptimization()
        }

        findViewById<Button>(R.id.ping).setOnClickListener { ping(it as Button) }
        findViewById<Button>(R.id.scan).setOnClickListener {
            startActivity(Intent(this, DeviceScanActivity::class.java))
        }

        findViewById<Button>(R.id.scanNearbyWifi).setOnClickListener {
            startActivity(Intent(this, WifiScanActivity::class.java))
        }

        findViewById<Button>(R.id.openSpeedTest).setOnClickListener {
            startActivity(Intent(this, SpeedTestActivity::class.java))
        }

        findViewById<Button>(R.id.navOverview).setOnClickListener { showCategory("overview") }
        findViewById<Button>(R.id.navWifi).setOnClickListener { showCategory("wifi") }
        findViewById<Button>(R.id.navCellular).setOnClickListener { showCategory("cellular") }
        findViewById<Button>(R.id.navTools).setOnClickListener { showCategory("tools") }
        showCategory("overview")
    }

    private fun showCategory(category: String) {
        findViewById<android.view.View>(R.id.sectionWifi).visibility =
            if (category == "wifi") android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.view.View>(R.id.sectionCellular).visibility =
            if (category == "cellular") android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.view.View>(R.id.sectionTools).visibility =
            if (category == "tools") android.view.View.VISIBLE else android.view.View.GONE

        val buttons = listOf(
            R.id.navOverview to "overview",
            R.id.navWifi to "wifi",
            R.id.navCellular to "cellular",
            R.id.navTools to "tools"
        )
        buttons.forEach { (id, key) ->
            findViewById<Button>(id).setBackgroundResource(
                if (category == key) R.drawable.bg_button_primary
                else R.drawable.bg_button_secondary
            )
            findViewById<Button>(id).setTextColor(
                if (category == key) Color.rgb(6, 43, 43) else Color.WHITE
            )
        }
    }

    /**
     * Minta HP tidak mematikan aplikasi ini demi hemat baterai. Tanpa ini, banyak HP
     * (Samsung, Xiaomi, Oppo, dll) tetap mematikan layanan status bar walau sudah
     * foreground service, terutama setelah aplikasi ditutup beberapa saat.
     */
    private fun askIgnoreBatteryOptimization() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                ))
            } catch (e: Exception) {
                // Sebagian HP (terutama custom ROM) tidak punya dialog ini; abaikan kalau gagal.
            }
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 2 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            findViewById<Switch>(R.id.speedSwitch).isChecked = true
        }
        if (code == 4) {
            if (results.indices.any { permissions[it] == Manifest.permission.READ_PHONE_STATE && results[it] == PackageManager.PERMISSION_GRANTED }) {
                startCellularDisplayInfoListener()
            }
            updateCellular()
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 31 && telephonyCallback != null &&
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                (getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager)
                    .unregisterTelephonyCallback(telephonyCallback!!)
            } catch (_: Exception) { }
        }
        telephonyCallback = null
        super.onDestroy()
    }

    private fun startCellularDisplayInfoListener() {
        if (Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED ||
            telephonyCallback != null
        ) return

        val callback = object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                cellularOverrideNetworkType = info.overrideNetworkType
                updateCellular()
            }
        }
        try {
            (getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager)
                .registerTelephonyCallback(mainExecutor, callback)
            telephonyCallback = callback
        } catch (_: Exception) { }
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun update() {
        val status = findViewById<TextView>(R.id.status)
        val statusDot = findViewById<android.view.View>(R.id.statusDot)
        val ssidValue = findViewById<TextView>(R.id.ssidValue)
        val signalValue = findViewById<TextView>(R.id.signalValue)
        val signalHint = findViewById<TextView>(R.id.signalHint)
        val bandValue = findViewById<TextView>(R.id.bandValue)
        val bandHint = findViewById<TextView>(R.id.bandHint)
        val linkValue = findViewById<TextView>(R.id.linkValue)
        val standardValue = findViewById<TextView>(R.id.standardValue)
        val ipValue = findViewById<TextView>(R.id.ipValue)
        val gatewayValue = findViewById<TextView>(R.id.gatewayValue)
        val graph = findViewById<SignalGraph>(R.id.graph)
        updateCellular()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork
        val caps = cm.getNetworkCapabilities(network)

        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            status.text = "WiFi terputus"
            status.setTextColor(Color.rgb(255, 125, 137))
            statusDot.backgroundTintList = ColorStateList.valueOf(Color.rgb(255, 125, 137))
            ssidValue.text = "Belum ada jaringan WiFi"
            signalValue.text = "— dBm"
            signalHint.text = "Tidak ada sinyal"
            bandValue.text = "— GHz"
            bandHint.text = "Band WiFi"
            linkValue.text = "— Mbps"
            standardValue.text = "—"
            ipValue.text = "—"
            gatewayValue.text = "—"
            graph.add(null)
            return
        }

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val w: WifiInfo = wifi.connectionInfo
        val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        status.text = if (online) "Internet aktif" else "Tanpa internet"
        val stateColor = if (online) Color.rgb(57, 214, 194) else Color.rgb(246, 199, 107)
        status.setTextColor(stateColor)
        statusDot.backgroundTintList = ColorStateList.valueOf(
            if (online) Color.rgb(85, 214, 158) else Color.rgb(246, 199, 107)
        )

        val ssid = w.ssid.trim('"').takeUnless { it == "<unknown ssid>" }
            ?: "(aktifkan Lokasi dan izinkan aksesnya)"
        val quality = when {
            w.rssi >= -50 -> "Sangat baik"
            w.rssi >= -60 -> "Baik"
            w.rssi >= -70 -> "Cukup"
            else -> "Lemah"
        }
        val band = when (w.frequency) {
            in 2400..2500 -> "2,4 GHz"
            in 4900..5924 -> "5 GHz"
            in 5925..7125 -> "6 GHz"
            else -> "?"
        }
        // 4 = 802.11n, 5 = ac, 6 = ax, 7 = ad, 8 = be
        val standard = if (Build.VERSION.SDK_INT < 30) "Perlu Android 11 ke atas" else when (w.wifiStandard) {
            1 -> "802.11a/b/g (lama)"
            4 -> "802.11n (Wi-Fi 4)"
            5 -> "802.11ac (Wi-Fi 5)"
            6 -> if (w.frequency >= 5925) "802.11ax (Wi-Fi 6E)" else "802.11ax (Wi-Fi 6)"
            7 -> "802.11ad (WiGig)"
            8 -> "802.11be (Wi-Fi 7)"
            else -> "Tidak diketahui"
        }
        val link = cm.getLinkProperties(network)
        val ip = link?.linkAddresses?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress ?: "-"
        val gateway = link?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress ?: "-"

        ssidValue.text = ssid
        signalValue.text = "${w.rssi} dBm"
        signalHint.text = quality
        signalHint.setTextColor(when (quality) {
            "Sangat baik", "Baik" -> Color.rgb(85, 214, 158)
            "Cukup" -> Color.rgb(246, 199, 107)
            else -> Color.rgb(255, 125, 137)
        })
        bandValue.text = band
        bandHint.text = "${w.frequency} MHz"
        linkValue.text = "${w.linkSpeed} Mbps"
        standardValue.text = standard
        ipValue.text = ip
        gatewayValue.text = gateway
        graph.add(w.rssi)
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun updateCellular() {
        val state = findViewById<TextView>(R.id.cellularStatus)
        val carrier = findViewById<TextView>(R.id.cellularCarrier)
        val type = findViewById<TextView>(R.id.cellularType)
        val signal = findViewById<TextView>(R.id.cellularSignal)
        val roaming = findViewById<TextView>(R.id.cellularRoaming)
        val speed = findViewById<TextView>(R.id.cellularSpeed)
        val usage = findViewById<TextView>(R.id.cellularUsage)

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cellularConnected = cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }
        val hasPermission = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            state.text = "Izin telepon diperlukan"
            carrier.text = "Izinkan akses Telepon untuk membaca operator dan sinyal."
            type.text = "—"
            signal.text = "—"
            roaming.text = "—"
        } else {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            carrier.text = tm.networkOperatorName.takeIf { it.isNotBlank() } ?: "Operator tidak diketahui"
            // Pada 5G NSA, Android sering melaporkan dataNetworkType=LTE.
            // TelephonyDisplayInfo memberi tahu apakah LTE sedang ditampilkan sebagai 5G.
            val isFiveG = tm.dataNetworkType == TelephonyManager.NETWORK_TYPE_NR ||
                (Build.VERSION.SDK_INT >= 31 && (
                    cellularOverrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
                    cellularOverrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
                ))
            type.text = when {
                isFiveG -> "5G"
                tm.dataNetworkType == TelephonyManager.NETWORK_TYPE_LTE -> "4G / LTE"
                else -> when (tm.dataNetworkType) {
                TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_HSUPA, TelephonyManager.NETWORK_TYPE_HSDPA,
                TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_EVDO_0,
                TelephonyManager.NETWORK_TYPE_EVDO_A, TelephonyManager.NETWORK_TYPE_EVDO_B,
                TelephonyManager.NETWORK_TYPE_EHRPD -> "3G"
                TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE,
                TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT,
                TelephonyManager.NETWORK_TYPE_IDEN -> "2G"
                else -> "Tidak diketahui"
                }
            }
            val ss = if (Build.VERSION.SDK_INT >= 28) tm.signalStrength else null
            val dbm = if (Build.VERSION.SDK_INT >= 29) ss?.cellSignalStrengths?.firstOrNull()?.dbm else null
            val level = ss?.level
            signal.text = if (dbm != null && dbm in -140..-20) {
                dbm.toString() + " dBm · " + (level ?: 0) + "/4"
            } else if (level != null) "Level " + level + "/4" else "Tidak tersedia"
            roaming.text = if (tm.isNetworkRoaming) "Aktif" else "Tidak"
            state.text = if (cellularConnected) "Data seluler terhubung" else "Data seluler tidak aktif"
        }

        val rx = TrafficStats.getMobileRxBytes()
        val tx = TrafficStats.getMobileTxBytes()
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = (now - lastMobileSample).coerceAtLeast(1L)
        if (rx >= 0 && tx >= 0 && lastMobileRx >= 0 && lastMobileTx >= 0) {
            val down = ((rx - lastMobileRx).coerceAtLeast(0L) * 1000L / elapsed)
            val up = ((tx - lastMobileTx).coerceAtLeast(0L) * 1000L / elapsed)
            speed.text = "↓ " + formatRate(down) + "   ↑ " + formatRate(up)
            usage.text = "Terpakai sejak perangkat menyala: " + formatBytes(rx + tx)
        } else {
            speed.text = "Tidak didukung perangkat"
            usage.text = "Penghitung trafik seluler tidak tersedia."
        }
        lastMobileRx = rx
        lastMobileTx = tx
        lastMobileSample = now
    }

    private fun formatRate(bytesPerSecond: Long): String = when {
        bytesPerSecond >= 1_048_576 -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1_048_576.0)
        else -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }

    private fun ping(button: Button) {
        val result = findViewById<TextView>(R.id.pingResult)
        button.isEnabled = false
        result.text = "Sedang menguji..."
        thread {
            val output = try {
                val p = ProcessBuilder("ping", "-c", "4", "-W", "2", "8.8.8.8")
                    .redirectErrorStream(true).start()
                val text = p.inputStream.bufferedReader().readText()
                p.waitFor()
                text
            } catch (e: Exception) {
                "Ping gagal: ${e.message}"
            }
            runOnUiThread {
                result.text = output
                button.isEnabled = true
            }
        }
    }
}

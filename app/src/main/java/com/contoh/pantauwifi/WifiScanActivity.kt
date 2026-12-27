package com.contoh.pantauwifi

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class WifiScanActivity : Activity() {
    private lateinit var wifiManager: WifiManager
    private lateinit var statusView: TextView
    private lateinit var countView: TextView
    private lateinit var resultsContainer: LinearLayout
    private lateinit var scanButton: Button
    private var receiverRegistered = false

    private val scanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val updated = intent?.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false) ?: false
            showResults(updated)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        buildScreen()
        registerScanReceiver()
        scanButton.setOnClickListener { startWifiScan() }

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            startWifiScan()
        } else {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 71)
        }
    }

    private fun buildScreen() {
        setContentView(R.layout.activity_wifi_scan)
        statusView = findViewById(R.id.wifiScanStatus)
        countView = findViewById(R.id.wifiScanCount)
        resultsContainer = findViewById(R.id.wifiScanResults)
        scanButton = findViewById(R.id.wifiScanButton)
    }

    private fun registerScanReceiver() {
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(scanReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(scanReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun startWifiScan() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            statusView.text = "Izin lokasi diperlukan untuk memindai WiFi."
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 71)
            return
        }
        if (!wifiManager.isWifiEnabled) {
            statusView.text = "Aktifkan WiFi terlebih dahulu."
            return
        }
        scanButton.isEnabled = false
        statusView.text = "Sedang memindai jaringan di sekitar..."
        try {
            val started = wifiManager.startScan()
            if (!started) {
                statusView.text = "Pemindaian dibatasi Android. Menampilkan hasil terakhir jika tersedia."
                showResults(false)
                scanButton.isEnabled = true
            }
        } catch (_: SecurityException) {
            statusView.text = "Izin lokasi tidak tersedia. Periksa izin aplikasi."
            scanButton.isEnabled = true
        } catch (e: Exception) {
            statusView.text = "Pemindaian gagal: ${e.message ?: "kesalahan tidak diketahui"}"
            scanButton.isEnabled = true
        }
    }

    @Suppress("DEPRECATION")
    private fun showResults(updated: Boolean) {
        scanButton.isEnabled = true
        val results = try {
            wifiManager.scanResults
                .distinctBy { it.BSSID }
                .sortedByDescending { it.level }
        } catch (_: SecurityException) {
            statusView.text = "Tidak dapat membaca hasil. Periksa izin lokasi."
            return
        } catch (_: Exception) {
            emptyList()
        }

        statusView.text = if (updated) "Pemindaian selesai" else "Hasil terakhir (pemindaian baru dibatasi Android)"
        countView.text = "${results.size} jaringan ditemukan"
        resultsContainer.removeAllViews()

        if (results.isEmpty()) {
            resultsContainer.addView(text(
                "Belum ada jaringan terdeteksi. Pastikan WiFi dan layanan Lokasi aktif, lalu coba lagi.",
                13, 0xFFCBD5E1.toInt(), false
            ).withTop(12))
            return
        }

        results.forEach { result ->
            resultsContainer.addView(createNetworkCard(result))
        }
    }

    private fun createNetworkCard(result: ScanResult): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            setBackgroundColor(0xFF142235.toInt())
        }
        val ssid = result.SSID.takeIf { it.isNotBlank() } ?: "(Jaringan tersembunyi)"
        card.addView(text(ssid, 16, 0xFFF1F5F9.toInt(), true))
        val providerView = text(
            "Provider: belum dapat diverifikasi (jaringan sekitar)",
            12, 0xFF9AAABD.toInt(), true
        ).withTop(5)
        card.addView(providerView)
        val connectedBssid = try {
            @Suppress("DEPRECATION")
            wifiManager.connectionInfo?.bssid
        } catch (_: Exception) { null }
        val isCurrentNetwork = !result.BSSID.isNullOrBlank() &&
            !connectedBssid.isNullOrBlank() &&
            result.BSSID.equals(connectedBssid, ignoreCase = true)
        if (isCurrentNetwork) {
            providerView.text = "Provider: memverifikasi jaringan yang sedang terhubung..."
            verifyConnectedProvider(providerView)
        }
        val security = securityLabel(result.capabilities ?: "")
        val securityColor = if (security.startsWith("Terbuka")) 0xFF65D6A6.toInt() else 0xFFF1C779.toInt()
        card.addView(text(security, 12, securityColor, true).withTop(5))
        val band = bandLabel(result.frequency)
        val channel = channelFor(result.frequency)
        val quality = when {
            result.level >= -50 -> "Sangat kuat"
            result.level >= -60 -> "Kuat"
            result.level >= -70 -> "Sedang"
            else -> "Lemah"
        }
        card.addView(text(
            "${result.level} dBm · $quality\n$band · Channel $channel\nBSSID: ${result.BSSID ?: "-"}",
            11, 0xFF9AAABD.toInt(), false
        ).withTop(7))
        return card.apply {
            val params = LinearLayout.LayoutParams(-1, -2)
            params.bottomMargin = dp(9)
            layoutParams = params
        }
    }

    /**
     * ISP hanya diverifikasi untuk WiFi yang sedang digunakan perangkat.
     * Jaringan sekitar yang belum dihubungkan tidak mengungkap ISP melalui scan WiFi.
     */
    private fun verifyConnectedProvider(target: TextView) {
        Thread {
            var provider = "Tidak dapat diverifikasi"
            var asn = ""
            var detail = ""
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("https://ipwho.is/").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 7000
                    readTimeout = 7000
                    setRequestProperty("Accept", "application/json")
                }
                if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    if (json.optBoolean("success", false)) {
                        val info = json.optJSONObject("connection")
                        provider = info?.optString("isp").orEmpty()
                            .takeIf { it.isNotBlank() && it != "null" }
                            ?: info?.optString("org").orEmpty()
                                .takeIf { it.isNotBlank() && it != "null" }
                                ?: provider
                        asn = info?.optString("asn").orEmpty()
                        detail = info?.optString("org").orEmpty()
                    }
                }
            } catch (_: Exception) {
                provider = "Gagal memverifikasi (periksa internet)"
            } finally {
                connection?.disconnect()
            }

            runOnUiThread {
                if (provider == "Tidak dapat diverifikasi" ||
                    provider.startsWith("Gagal memverifikasi")) {
                    target.text = "Provider jaringan terhubung: $provider"
                    target.setTextColor(0xFFF1C779.toInt())
                } else {
                    val suffix = listOf(asn.takeIf { it.isNotBlank() }, detail.takeIf { it.isNotBlank() })
                        .filterNotNull().distinct().joinToString(" · ")
                    target.text = "ISP terdeteksi: $provider" +
                        if (suffix.isNotBlank()) "\\n$suffix" else ""
                    target.setTextColor(0xFF42D6C2.toInt())
                }
            }
        }.start()
    }

    private fun securityLabel(capabilities: String): String {
        val value = capabilities.uppercase()
        return when {
            value.contains("WPA3") || value.contains("SAE") -> "Keamanan WPA3"
            value.contains("WPA2") || value.contains("RSN") -> "Keamanan WPA2"
            value.contains("WPA") -> "Keamanan WPA"
            value.contains("WEP") -> "Keamanan WEP (lama)"
            value.contains("EAP") -> "Keamanan Enterprise (802.1X)"
            value.contains("OWE") -> "OWE · terbuka terenkripsi (tanpa password)"
            else -> "Terbuka · tanpa password"
        }
    }

    private fun bandLabel(frequency: Int): String = when (frequency) {
        in 2400..2500 -> "2,4 GHz · ${frequency} MHz"
        in 4900..5924 -> "5 GHz · ${frequency} MHz"
        in 5925..7125 -> "6 GHz · ${frequency} MHz"
        else -> "${frequency} MHz"
    }

    private fun channelFor(frequency: Int): String {
        val channel = when (frequency) {
            2484 -> 14
            in 2412..2472 -> (frequency - 2407) / 5
            in 5000..5895 -> (frequency - 5000) / 5
            in 5955..7115 -> (frequency - 5950) / 5
            else -> return "?"
        }
        return channel.toString()
    }

    private fun text(value: String, size: Int, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun TextView.withTop(margin: Int): TextView = apply {
        val p = LinearLayout.LayoutParams(-1, -2)
        p.topMargin = dp(margin)
        layoutParams = p
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 71) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startWifiScan()
            else statusView.text = "Izin lokasi ditolak. Android memerlukannya untuk hasil scan WiFi."
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(scanReceiver) } catch (_: Exception) { }
            receiverRegistered = false
        }
        super.onDestroy()
    }
}

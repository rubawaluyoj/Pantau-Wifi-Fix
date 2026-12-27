package com.contoh.pantauwifi

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Switch
import android.widget.Toast
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Memindai perangkat yang merespons pada jaringan WiFi aktif.
 * Untuk eduroam kampus, bila HP mendapat alamat 10.24.16.x atau 10.24.24.x,
 * pemindaian mencakup kedua rentang /24 tersebut. Jangkauan tetap bergantung
 * pada routing dan kebijakan firewall/client isolation jaringan kampus.
 */
class DeviceScanActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: ArrayAdapter<String>
    private var pool: ExecutorService? = null

    private lateinit var store: DeviceStore
    private data class Row(val key: String, val ip: String, val name: String, val mac: String, val vendor: String, val online: Boolean = true)
    private val rows = mutableListOf<Row>()

    private val monitorRefresh = object : Runnable {
        override fun run() {
            if (DeviceMonitorService.running) refreshMonitoredDevices()
            handler.postDelayed(this, 5000)
        }
    }

    private val mdnsTypes = listOf(
        "_device-info._tcp.", "_airplay._tcp.", "_googlecast._tcp.",
        "_raop._tcp.", "_http._tcp.", "_ipp._tcp.", "_workstation._tcp.",
        "_smb._tcp.", "_ssh._tcp.", "_printer._tcp."
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        findViewById<TextView>(R.id.backButton).setOnClickListener { finish() }
        store = DeviceStore(this)
        adapter = ArrayAdapter(this, R.layout.item_device, R.id.deviceText, mutableListOf())
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            val row = rows.getOrNull(position) ?: return@OnItemClickListener
            startActivity(Intent(this, DeviceDetailActivity::class.java).apply {
                putExtra("key", row.key)
                putExtra("ip", row.ip)
                putExtra("name", row.name)
                putExtra("mac", row.mac)
                putExtra("vendor", row.vendor)
            })
        }
        findViewById<Button>(R.id.startScan).setOnClickListener { startScan(it as Button) }

        val monitorSwitch = findViewById<Switch>(R.id.monitorSwitch)
        monitorSwitch.isChecked = DeviceMonitorService.running
        monitorSwitch.setOnCheckedChangeListener { _, enabled ->
            val serviceIntent = Intent(this, DeviceMonitorService::class.java)
            if (enabled) {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    monitorSwitch.isChecked = false
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
                    return@setOnCheckedChangeListener
                }
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent)
                else startService(serviceIntent)
            } else {
                stopService(serviceIntent)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            findViewById<Switch>(R.id.monitorSwitch).isChecked = true
        }
    }

    override fun onResume() {
        super.onResume()
        findViewById<Switch>(R.id.monitorSwitch).isChecked = DeviceMonitorService.running
        handler.removeCallbacks(monitorRefresh)
        handler.post(monitorRefresh)
    }

    override fun onPause() {
        handler.removeCallbacks(monitorRefresh)
        super.onPause()
    }

    private fun refreshMonitoredDevices() {
        val snapshot = store.all().toList().sortedByDescending { it.second.online }
        rows.clear()
        adapter.clear()
        snapshot.forEach { (key, info) ->
            val mac = if (key.startsWith("mac:")) key.removePrefix("mac:") else "-"
            val name = info.label ?: "Perangkat tidak dikenal"
            val vendor = VendorLookup.vendorFor(mac)
            rows.add(Row(key, info.lastIp, name, mac, vendor, info.online))
            val state = if (info.online) "ONLINE" else "OFFLINE"
            adapter.add("${info.lastIp}   ·   $name\n$state  •  Vendor $vendor  •  MAC $mac")
        }
        val onlineCount = snapshot.count { it.second.online }
        findViewById<TextView>(R.id.progress).text =
            "Pemantauan otomatis aktif · $onlineCount online · ${snapshot.size - onlineCount} offline"
    }

    override fun onDestroy() {
        pool?.shutdownNow()
        super.onDestroy()
    }

    private fun localBaseIp(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val link = cm.getLinkProperties(network) ?: return null
        val ip = link.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
            ?: return null
        return ip.substringBeforeLast('.')
    }

    /**
     * eduroam kampus yang digunakan memiliki dua rentang yang ingin dipantau.
     * Saat HP berada di salah satunya, sertakan keduanya. Untuk WiFi lain,
     * pemindaian tetap terbatas ke subnet /24 tempat HP mendapat alamat IP.
     */
    private fun scanBases(localBase: String): List<String> {
        val campusBases = listOf("10.24.16", "10.24.24")
        return if (localBase in campusBases) campusBases else listOf(localBase)
    }

    /** Membaca alamat MAC host langsung dari entri ARP untuk IP yang sedang diperiksa. */
    private fun macFor(ip: String): String? = try {
        File("/proc/net/arp").readLines()
            .drop(1)
            .firstOrNull { it.startsWith("$ip ") }
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.getOrNull(3)
            ?.takeIf { it != "00:00:00:00:00:00" }
    } catch (e: Exception) {
        null
    }

    /** Mencoba NetBIOS Name Service (port 137 UDP) - biasanya hanya dijawab laptop/PC Windows. */
    private fun nbnsName(ip: String): String? = try {
        DatagramSocket().use { socket ->
            socket.soTimeout = 300
            val query = byteArrayOf(
                0x82.toByte(), 0x94.toByte(), 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x20,
                0x43, 0x4B, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x00,
                0x00, 0x21,
                0x00, 0x01
            )
            val addr = InetAddress.getByName(ip)
            socket.send(DatagramPacket(query, query.size, addr, 137))
            val buf = ByteArray(512)
            socket.receive(DatagramPacket(buf, buf.size))
            parseNbns(buf)
        }
    } catch (e: Exception) {
        null
    }

    private fun parseNbns(buf: ByteArray): String? {
        if (buf.size < 58) return null
        val numNames = buf[56].toInt() and 0xFF
        var offset = 57
        var result: String? = null
        for (i in 0 until numNames) {
            if (offset + 18 > buf.size) break
            val name = String(buf, offset, 15, Charsets.US_ASCII).trim(' ', '\u0000')
            val suffix = buf[offset + 15].toInt() and 0xFF
            if (name.isNotBlank()) {
                if (result == null || suffix == 0x00) result = name
            }
            offset += 18
        }
        return result
    }

    /** Mengambil judul halaman web perangkat jika ia punya server web sendiri (router/printer/smart TV). */
    private fun httpTitle(ip: String): String? = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, 80), 250)
            socket.soTimeout = 300
            socket.getOutputStream().write("GET / HTTP/1.0\r\nHost: $ip\r\n\r\n".toByteArray())
            val resp = socket.getInputStream().bufferedReader().readText()
            Regex("<title>(.*?)</title>", RegexOption.IGNORE_CASE)
                .find(resp)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Memeriksa host seperti pada APK acuan: ping sistem terlebih dahulu, lalu
     * fallback ke lima port TCP yang memang dipakai APK bila ping tidak menjawab.
     */
    private fun isUp(ip: String): Boolean {
        val pingResponded = try {
            val process = ProcessBuilder("ping", "-c", "3", "-W", "1", ip)
                .redirectErrorStream(true)
                .start()
            process.waitFor(4000, TimeUnit.MILLISECONDS) && process.exitValue() == 0
        } catch (e: Exception) {
            false
        }
        if (pingResponded) return true

        return try {
            val address = InetAddress.getByName(ip)
            intArrayOf(22, 8080, 80, 443, 445).any { port ->
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(address, port), 120)
                    }
                    true
                } catch (e: Exception) {
                    false
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Menyiarkan browse mDNS selama durationMs, lalu mengembalikan peta IP -> nama yang ditemukan. */
    private fun scanMdns(durationMs: Long, callback: (Map<String, String>) -> Unit) {
        val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = ConcurrentHashMap<String, String>()
        val listeners = mdnsTypes.map { type ->
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String?) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    try {
                        nsd.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                si.host?.hostAddress?.let { found[it] = si.serviceName }
                            }
                        })
                    } catch (e: Exception) { /* abaikan, lanjut ke layanan berikutnya */ }
                }
                override fun onServiceLost(service: NsdServiceInfo?) {}
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            }
            try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) } catch (e: Exception) {}
            listener
        }
        handler.postDelayed({
            listeners.forEach { try { nsd.stopServiceDiscovery(it) } catch (e: Exception) {} }
            handler.postDelayed({ callback(found) }, 400)
        }, durationMs)
    }

    private fun startScan(button: Button) {
        val localBase = localBaseIp()
        val progress = findViewById<TextView>(R.id.progress)
        if (localBase == null) {
            progress.text = "Tidak terhubung ke WiFi."
            return
        }
        val bases = scanBases(localBase)
        button.isEnabled = false
        adapter.clear()
        rows.clear()
        val targetLabel = bases.joinToString(" dan ") { "$it.x" }
        progress.text = "Menyiapkan pemindaian $targetLabel..."

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("pantauwifi-mdns").apply { setReferenceCounted(true); acquire() }

        scanMdns(3000) { mdnsNames ->
            try { lock.release() } catch (e: Exception) {}
            runPingSweep(bases, mdnsNames, button, progress)
        }
    }

    private fun runPingSweep(
        bases: List<String>,
        mdnsNames: Map<String, String>,
        button: Button,
        progress: TextView
    ) {
        val done = AtomicInteger(0)
        val visibleCount = AtomicInteger(0)
        val seenKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        // Hanya subnet yang terbukti memiliki setidaknya satu host yang merespons
        // dipakai untuk pembaruan status offline; subnet tanpa respons bisa diblokir kampus.
        val responsivePrefixes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val totalTargets = bases.size * 254
        val targetLabel = bases.joinToString(" + ") { "$it.x" }
        progress.text = "Memindai $targetLabel · 0/$totalTargets..."

        // 32 worker menjaga pemindaian paralel tetap wajar untuk ponsel.
        val executor = Executors.newFixedThreadPool(32)
        pool = executor
        bases.forEach { base ->
            for (host in 1..254) {
                executor.execute {
                    val ip = "$base.$host"
                    val pinged = try { isUp(ip) } catch (e: Exception) { false }
                    if (pinged) {
                        responsivePrefixes.add(base)
                        val mac = macFor(ip) ?: "-"
                        val key = store.keyFor(ip, mac)
                        val discoveredHostName = mdnsNames[ip]?.takeIf { it.isNotBlank() }
                            ?: nbnsName(ip)
                            ?: httpTitle(ip)
                        val customLabel = store.labelFor(key)
                        val name = customLabel ?: discoveredHostName ?: "Perangkat tidak dikenal"
                        val vendor = VendorLookup.vendorFor(mac)

                        // Semua host yang merespons ditampilkan, termasuk yang tidak memiliki hostname.
                        seenKeys.add(key)
                        store.recordSeen(key, ip, System.currentTimeMillis())
                        visibleCount.incrementAndGet()
                        handler.post {
                            rows.add(Row(key, ip, name, mac, vendor))
                            adapter.add("$ip   ·   $name\nVendor (perkiraan): $vendor  •  MAC $mac")
                        }
                    }
                    val n = done.incrementAndGet()
                    handler.post {
                        progress.text = "Memindai $targetLabel · $n/$totalTargets · ${visibleCount.get()} online"
                    }
                }
            }
        }
        executor.shutdown()
        Thread {
            // 508 alamat dengan ping berulang dapat memerlukan lebih dari 60 detik.
            // Jangan tandai perangkat offline bila pemindaian belum benar-benar selesai.
            val completed = try {
                executor.awaitTermination(120, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (completed) {
                store.recordMissing(seenKeys, responsivePrefixes, System.currentTimeMillis())
            } else {
                executor.shutdownNow()
            }
            handler.post {
                button.isEnabled = true
                progress.text = if (completed) {
                    "Selesai. ${visibleCount.get()} online"
                } else {
                    "Waktu pemindaian habis. ${seenKeys.size} perangkat merespons; status offline tidak diperbarui karena pemindaian belum lengkap."
                }
                if (completed) {
                    Toast.makeText(
                        this,
                        "${visibleCount.get()} perangkat online ditemukan pada $targetLabel. Ketuk perangkat untuk melihat riwayat.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }
}

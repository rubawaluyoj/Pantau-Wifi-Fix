package com.contoh.pantauwifi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DeviceMonitorService : Service() {
    companion object {
        @Volatile var running = false
        private const val STATUS_CHANNEL = "device_monitor_status"
        private const val EVENT_CHANNEL = "device_monitor_events"
        private const val STATUS_ID = 410
        private const val EVENT_ID = 411
        private const val INTERVAL_MS = 30_000L
        private const val ACTION_STOP = "com.contoh.pantauwifi.STOP_DEVICE_MONITOR"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val store by lazy { DeviceStore(this) }
    @Volatile private var scanning = false
    @Volatile private var stopped = false

    private val cycle = object : Runnable {
        override fun run() {
            if (stopped || scanning) return
            val bases = scanBases()
            if (bases.isEmpty()) {
                updateStatus("Menunggu koneksi WiFi")
                handler.postDelayed(this, INTERVAL_MS)
                return
            }
            scanning = true
            updateStatus("Memeriksa " + bases.joinToString(" + ") { it + ".x" })
            Thread {
                try {
                    scanNetwork(bases)
                } finally {
                    scanning = false
                    if (!stopped) {
                        updateStatus("Aktif · pemeriksaan berikutnya 30 detik")
                        handler.postDelayed(this, INTERVAL_MS)
                    }
                }
            }.start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        running = true
        startForeground(STATUS_ID, statusNotification("Menyiapkan pemantauan"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoring()
            return START_NOT_STICKY
        }
        stopped = false
        handler.removeCallbacks(cycle)
        handler.post(cycle)
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        running = false
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(STATUS_CHANNEL, "Pemantauan perangkat", NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(EVENT_CHANNEL, "Perubahan perangkat WiFi", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    @Suppress("DEPRECATION")
    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel)
        else Notification.Builder(this)

    private fun statusNotification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 41, Intent(this, DeviceScanActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 42, Intent(this, DeviceMonitorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return builder(STATUS_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Pantau WiFi · Pemantauan aktif")
            .setContentText(message)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "Hentikan", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateStatus(message: String) {
        getSystemService(NotificationManager::class.java).notify(STATUS_ID, statusNotification(message))
    }

    private fun notifyChange(title: String, message: String) {
        val open = PendingIntent.getActivity(this, 43, Intent(this, DeviceScanActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = builder(EVENT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(EVENT_ID + (System.currentTimeMillis() % 10000).toInt(), notification)
    }

    private fun stopMonitoring() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun scanBases(): List<String> {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return emptyList()
        val caps = cm.getNetworkCapabilities(network) ?: return emptyList()
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return emptyList()
        val link = cm.getLinkProperties(network) ?: return emptyList()
        val ip = link.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress ?: return emptyList()
        val localBase = ip.substringBeforeLast('.')
        val campusBases = listOf("10.24.16", "10.24.24")
        return if (localBase in campusBases) campusBases else listOf(localBase)
    }

    private fun macFor(ip: String): String? = try {
        File("/proc/net/arp").readLines().drop(1).firstOrNull { it.startsWith("$ip ") }
            ?.trim()?.split(Regex("\\s+"))?.getOrNull(3)?.takeIf { it != "00:00:00:00:00:00" }
    } catch (_: Exception) { null }

    private fun hostResponds(ip: String): Boolean {
        val ping = try {
            val process = ProcessBuilder("ping", "-c", "1", "-W", "1", ip)
                .redirectOutput(File("/dev/null")).redirectErrorStream(true).start()
            val done = process.waitFor(1400, TimeUnit.MILLISECONDS)
            if (!done) process.destroyForcibly()
            done && process.exitValue() == 0
        } catch (_: Exception) { false }
        if (ping) return true
        return intArrayOf(80, 443, 8080, 22, 445).any { port ->
            try {
                Socket().use { it.connect(InetSocketAddress(ip, port), 180) }
                true
            } catch (_: Exception) { false }
        }
    }

    private fun scanNetwork(bases: List<String>) {
        val before = store.all()
        val seen = ConcurrentHashMap.newKeySet<String>()
        val responsive = ConcurrentHashMap.newKeySet<String>()
        val onlineCount = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(48)
        bases.forEach { base ->
            for (host in 1..254) {
                executor.execute {
                    val ip = "$base.$host"
                    if (hostResponds(ip)) {
                        responsive.add(base)
                        val mac = macFor(ip) ?: "-"
                        val key = store.keyFor(ip, mac)
                        seen.add(key)
                        onlineCount.incrementAndGet()
                        store.recordSeen(key, ip, System.currentTimeMillis())
                    }
                }
            }
        }
        executor.shutdown()
        val complete = try { executor.awaitTermination(45, TimeUnit.SECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (!complete) {
            executor.shutdownNow()
            updateStatus("Pemindaian belum lengkap · status offline tidak diubah")
            return
        }

        store.recordMissing(seen, responsive, System.currentTimeMillis())
        val after = store.all()
        after.forEach { (key, current) ->
            val previous = before[key]
            val label = current.label?.takeIf { it.isNotBlank() } ?: current.lastIp
            when {
                previous == null && current.online -> notifyChange("Perangkat baru terdeteksi", "$label · ${current.lastIp}")
                previous != null && !previous.online && current.online -> notifyChange("Perangkat kembali online", "$label · ${current.lastIp}")
                previous != null && previous.online && !current.online -> notifyChange("Perangkat offline", "$label · ${current.lastIp}")
            }
        }
        updateStatus("${onlineCount.get()} perangkat online · siklus selesai")
    }
}
package com.contoh.pantauwifi

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.Random
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

class SpeedTestActivity : Activity() {
    companion object {
        // LibreSpeed public nodes. Avoid nodes that have recently returned DNS
        // failures or expired TLS certificates on user devices.
        private val SERVER_URLS = listOf(
            "https://in1.backend.librespeed.org/",
            "https://librespeed.a573.net/backend/",
            "https://de4.backend.librespeed.org/",
            "https://speedtest.dsgroupmedia.com/backend/"
        )
        private const val DOWNLOAD_MB = 10
        private const val UPLOAD_BYTES = 5 * 1024 * 1024
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var selectedNetwork: Network? = null
    @Volatile private var activeBaseUrl: String? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var selectedTransport = NetworkCapabilities.TRANSPORT_WIFI
    private var running = false

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var download: TextView
    private lateinit var upload: TextView
    private lateinit var ping: TextView
    private lateinit var jitter: TextView
    private lateinit var startButton: Button
    private lateinit var cancelButton: Button
    private lateinit var wifiButton: Button
    private lateinit var cellularButton: Button
    private lateinit var serverLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_speed_test)
        status = findViewById(R.id.testStatus)
        progress = findViewById(R.id.testProgress)
        download = findViewById(R.id.resultDownload)
        upload = findViewById(R.id.resultUpload)
        ping = findViewById(R.id.resultPing)
        jitter = findViewById(R.id.resultJitter)
        startButton = findViewById(R.id.startSpeedTest)
        cancelButton = findViewById(R.id.cancelSpeedTest)
        wifiButton = findViewById(R.id.selectWifi)
        cellularButton = findViewById(R.id.selectCellular)
        serverLabel = findViewById(R.id.testServer)
        wifiButton.setOnClickListener { selectTransport(NetworkCapabilities.TRANSPORT_WIFI) }
        cellularButton.setOnClickListener { selectTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeCaps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        val initialTransport = when {
            activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> NetworkCapabilities.TRANSPORT_WIFI
            activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> NetworkCapabilities.TRANSPORT_CELLULAR
            else -> NetworkCapabilities.TRANSPORT_WIFI
        }
        selectTransport(initialTransport)
        startButton.setOnClickListener { startTest() }
        cancelButton.setOnClickListener { cancelTest() }
    }

    private fun startTest() {
        if (running) return
        cancelled = false
        running = true
        activeConnection = null
        progress.progress = 0
        download.text = "—"
        upload.text = "—"
        ping.text = "— ms"
        jitter.text = "— ms"
        startButton.isEnabled = false
        startButton.text = "MENGUJI..."
        cancelButton.visibility = View.VISIBLE
        cancelButton.isEnabled = true
        status.text = "Menghubungkan ke jaringan yang dipilih..."
        executor.execute {
            try {
                acquireSelectedNetwork()
                checkCancelled()
                findWorkingServer()
                checkCancelled()
                val latencies = measurePing()
                val averagePing = latencies.average()
                val averageJitter = if (latencies.size > 1) {
                    latencies.zipWithNext { a, b -> abs(a - b) }.average()
                } else 0.0
                publish {
                    ping.text = String.format(java.util.Locale.US, "%.1f ms", averagePing)
                    jitter.text = String.format(java.util.Locale.US, "%.1f ms", averageJitter)
                }
                checkCancelled()
                publishPhase("Mengukur download...", 18)
                val downloadMbps = measureDownload()
                publish { download.text = String.format(java.util.Locale.US, "%.2f", downloadMbps) }
                checkCancelled()
                publishPhase("Mengukur upload...", 62)
                val uploadMbps = measureUpload()
                publish {
                    upload.text = String.format(java.util.Locale.US, "%.2f", uploadMbps)
                    progress.progress = 100
                    status.text = "Pengujian selesai"
                }
                finishUi()
            } catch (_: TestCancelledException) {
                publish { status.text = "Pengujian dibatalkan" }
                finishUi()
            } catch (e: Exception) {
                val message = when {
                    e is java.net.UnknownHostException || rootCauseMessage(e).contains("EAI_NODATA", true) -> "DNS server speedtest tidak ditemukan di jaringan ini. Server alternatif sudah dicoba; periksa Private DNS atau coba jaringan lain."
                    e is java.net.SocketTimeoutException -> "Server speedtest terlalu lama merespons. Coba ulangi."
                    e.message?.contains("HTTP 4", true) == true -> "Server menolak pengujian. Coba lagi nanti."
                    else -> "Tes gagal: ${rootCauseMessage(e)}"
                }
                publish { status.text = message }
                finishUi()
            } finally {
                releaseSelectedNetwork()
            }
        }
    }

    private fun selectTransport(transport: Int) {
        if (running) return
        selectedTransport = transport
        val wifiSelected = transport == NetworkCapabilities.TRANSPORT_WIFI
        wifiButton.isSelected = wifiSelected
        cellularButton.isSelected = !wifiSelected
        wifiButton.alpha = if (wifiSelected) 1f else 0.65f
        cellularButton.alpha = if (wifiSelected) 0.65f else 1f
        serverLabel.text = if (wifiSelected) "Jalur uji: WiFi" else "Jalur uji: Data Seluler (4G/5G)"
        status.text = if (wifiSelected) "Mode WiFi dipilih" else "Mode data seluler dipilih"
    }

    private fun acquireSelectedNetwork() {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val latch = CountDownLatch(1)
        var unavailable = false
        val request = NetworkRequest.Builder()
            .addTransportType(selectedTransport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                selectedNetwork = network
                latch.countDown()
            }
            override fun onUnavailable() {
                unavailable = true
                latch.countDown()
            }
        }
        networkCallback = callback
        try {
            manager.requestNetwork(request, callback)
        } catch (e: Exception) {
            networkCallback = null
            throw IllegalStateException(if (selectedTransport == NetworkCapabilities.TRANSPORT_CELLULAR) "Tidak dapat meminta jaringan seluler. Pastikan data seluler aktif." else "Tidak dapat meminta jaringan WiFi.", e)
        }
        val available = latch.await(20, TimeUnit.SECONDS)
        if (!available || selectedNetwork == null || unavailable) {
            releaseSelectedNetwork()
            throw IllegalStateException(if (selectedTransport == NetworkCapabilities.TRANSPORT_CELLULAR) "Jaringan seluler tidak tersedia. Aktifkan data seluler dan coba lagi." else "Jaringan WiFi tidak tersedia. Sambungkan WiFi dan coba lagi.")
        }
        publish { status.text = if (selectedTransport == NetworkCapabilities.TRANSPORT_CELLULAR) "Jaringan seluler ditemukan, memeriksa server..." else "WiFi ditemukan, memeriksa server..." }
    }

    /**
     * Probe each LibreSpeed endpoint over the selected Android Network before measuring.
     * This prevents one unavailable server from being mistaken for an internet outage.
     */
    private fun findWorkingServer() {
        val network = selectedNetwork ?: throw IllegalStateException("Jaringan uji belum tersedia")
        val failures = mutableListOf<String>()
        for (baseUrl in SERVER_URLS) {
            checkCancelled()
            var connection: HttpURLConnection? = null
            try {
                connection = network.openConnection(URL(baseUrl + "empty.php?probe=${System.nanoTime()}")) as HttpURLConnection
                connection.connectTimeout = 8_000
                connection.readTimeout = 10_000
                connection.useCaches = false
                connection.setRequestProperty("Cache-Control", "no-cache, no-store")
                val code = connection.responseCode
                if (code in 200..299) {
                    activeBaseUrl = baseUrl
                    val host = baseUrl.removePrefix("https://").substringBefore("/")
                    publish { serverLabel.text = "Server: $host" }
                    return
                }
                failures.add("$baseUrl (HTTP $code)")
            } catch (e: Exception) {
                failures.add("$baseUrl (${rootCauseMessage(e)})")
            } finally {
                connection?.disconnect()
            }
        }
        activeBaseUrl = null
        throw IllegalStateException("Server Speedtest tidak dapat dijangkau. Detail: " + failures.joinToString(" | "))
    }

    private fun rootCauseMessage(error: Throwable): String {
        var cause = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return cause.message ?: cause.javaClass.simpleName
    }

    private fun releaseSelectedNetwork() {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = networkCallback
        if (callback != null) {
            try { manager.unregisterNetworkCallback(callback) } catch (_: Exception) { }
        }
        networkCallback = null
        selectedNetwork = null
        activeBaseUrl = null
    }

    private fun measurePing(): List<Double> {
        publishPhase("Mengukur ping dan jitter...", 4)
        val samples = mutableListOf<Double>()
        repeat(6) { index ->
            checkCancelled()
            val connection = openConnection("empty.php?nocache=${System.nanoTime()}", "GET")
            val started = SystemClock.elapsedRealtimeNanos()
            try {
                val code = connection.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                connection.inputStream.use { it.read() }
                val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                if (index > 0) samples.add(elapsed)
            } finally {
                connection.disconnect()
                activeConnection = null
            }
            publish { progress.progress = 5 + (index + 1) * 2 }
        }
        if (samples.isEmpty()) throw IllegalStateException("Ping tidak memperoleh sampel")
        return samples
    }

    private fun measureDownload(): Double {
        checkCancelled()
        val connection = openConnection("garbage.php?ckSize=$DOWNLOAD_MB&nocache=${System.nanoTime()}", "GET")
        val started = SystemClock.elapsedRealtimeNanos()
        var received = 0L
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            BufferedInputStream(connection.inputStream).use { input ->
                val buffer = ByteArray(64 * 1024)
                var lastUpdate = SystemClock.elapsedRealtime()
                while (true) {
                    checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUpdate >= 250) {
                        val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000_000.0
                        val current = if (elapsed > 0) received * 8.0 / elapsed / 1_000_000.0 else 0.0
                        publish {
                            status.text = String.format(java.util.Locale.US, "Download %.1f Mbps", current)
                            progress.progress = (18 + (received * 42 / (DOWNLOAD_MB * 1024L * 1024L)).toInt()).coerceIn(18, 60)
                        }
                        lastUpdate = now
                    }
                }
            }
        } finally {
            connection.disconnect()
            activeConnection = null
        }
        val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000_000.0
        if (received <= 0 || elapsed <= 0) throw IllegalStateException("Data download kosong")
        return received * 8.0 / elapsed / 1_000_000.0
    }

    private fun measureUpload(): Double {
        checkCancelled()
        val connection = openConnection("empty.php?nocache=${System.nanoTime()}", "POST")
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/octet-stream")
        connection.setFixedLengthStreamingMode(UPLOAD_BYTES)
        val random = Random()
        val buffer = ByteArray(64 * 1024)
        var sent = 0
        val started = SystemClock.elapsedRealtimeNanos()
        try {
            connection.outputStream.use { output ->
                while (sent < UPLOAD_BYTES) {
                    checkCancelled()
                    val count = minOf(buffer.size, UPLOAD_BYTES - sent)
                    random.nextBytes(buffer)
                    output.write(buffer, 0, count)
                    sent += count
                    val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000_000.0
                    val current = if (elapsed > 0) sent * 8.0 / elapsed / 1_000_000.0 else 0.0
                    publish {
                        status.text = String.format(java.util.Locale.US, "Upload %.1f Mbps", current)
                        progress.progress = (62 + sent * 36 / UPLOAD_BYTES).coerceIn(62, 98)
                    }
                }
            }
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            connection.inputStream.use { it.read() }
        } finally {
            connection.disconnect()
            activeConnection = null
        }
        val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000_000.0
        if (elapsed <= 0) throw IllegalStateException("Durasi upload tidak valid")
        return UPLOAD_BYTES * 8.0 / elapsed / 1_000_000.0
    }

    private fun openConnection(path: String, method: String): HttpURLConnection {
        checkCancelled()
        val network = selectedNetwork ?: throw IllegalStateException("Jaringan uji belum tersedia")
        val baseUrl = activeBaseUrl ?: throw IllegalStateException("Server speedtest belum dipilih")
        val connection = (network.openConnection(URL(baseUrl + path)) as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 35_000
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache, no-store")
            setRequestProperty("Pragma", "no-cache")
            setRequestProperty("User-Agent", "PantauWiFi-Android-SpeedTest/1.0")
        }
        activeConnection = connection
        return connection
    }

    private fun checkCancelled() {
        if (cancelled || Thread.currentThread().isInterrupted) throw TestCancelledException()
    }

    private fun publishPhase(message: String, value: Int) = publish {
        status.text = message
        progress.progress = value
    }

    private fun publish(action: () -> Unit) {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) action()
        }
    }

    private fun finishUi() {
        publish {
            running = false
            startButton.isEnabled = true
            startButton.text = "ULANGI SPEEDTEST"
            cancelButton.visibility = View.GONE
        }
    }

    private fun cancelTest() {
        if (!running) return
        cancelled = true
        activeConnection?.disconnect()
        status.text = "Membatalkan pengujian..."
        cancelButton.isEnabled = false
    }

    override fun onDestroy() {
        cancelled = true
        activeConnection?.disconnect()
        releaseSelectedNetwork()
        executor.shutdownNow()
        super.onDestroy()
    }

    private class TestCancelledException : Exception()
}

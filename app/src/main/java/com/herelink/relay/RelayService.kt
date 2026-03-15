package com.herelink.relay

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RelayService : Service() {

    companion object {
        private const val TAG = "HerelinkRelay"
        private const val CHANNEL_ID = "herelink_relay"
        private const val NOTIFICATION_ID = 1

        // SharedPreferences keys
        const val PREF_FILE        = "relay_prefs"
        const val PREF_GCS_IP      = "gcs_ip"
        const val PREF_GCS_PORT    = "gcs_port"
        const val PREF_LISTEN_PORT = "listen_port"
        const val PREF_RTSP_ENABLE = "rtsp_enable"
        const val PREF_AIRUNIT_IP  = "airunit_ip"
        const val PREF_RTSP_PORT   = "rtsp_port"

        // Defaults
        const val DEFAULT_LISTEN_PORT = 14551
        const val DEFAULT_GCS_PORT    = 14550
        const val DEFAULT_AIRUNIT_IP  = "192.168.0.10"
        const val DEFAULT_RTSP_PORT   = 8554

        fun start(context: Context) {
            val intent = Intent(context, RelayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RelayService::class.java))
        }
    }

    private val executor = Executors.newCachedThreadPool()
    private val running  = AtomicBoolean(false)

    private var mavSocket:    DatagramSocket? = null
    private var rtspServer:   ServerSocket?   = null
    private var wakeLock:     PowerManager.WakeLock? = null

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:wakelock").apply {
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("起動中..."))

        if (!running.getAndSet(true)) {
            val prefs      = getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            val gcsIp      = prefs.getString(PREF_GCS_IP, "")      ?: ""
            val gcsPort    = prefs.getInt(PREF_GCS_PORT,    DEFAULT_GCS_PORT)
            val listenPort = prefs.getInt(PREF_LISTEN_PORT, DEFAULT_LISTEN_PORT)
            val rtspEnable = prefs.getBoolean(PREF_RTSP_ENABLE, true)
            val airunitIp  = prefs.getString(PREF_AIRUNIT_IP, DEFAULT_AIRUNIT_IP) ?: DEFAULT_AIRUNIT_IP
            val rtspPort   = prefs.getInt(PREF_RTSP_PORT, DEFAULT_RTSP_PORT)

            executor.submit { runMavlinkRelay(listenPort, gcsIp, gcsPort) }
            if (rtspEnable) {
                executor.submit { runRtspProxy(airunitIp, rtspPort) }
            }
        }

        // START_STICKY: サービスが強制終了されても再起動する
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        mavSocket?.close()
        rtspServer?.close()
        executor.shutdownNow()
        wakeLock?.release()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // MAVLink UDP 双方向リレー
    // -------------------------------------------------------------------------

    private fun runMavlinkRelay(listenPort: Int, gcsIp: String, gcsPort: Int) {
        // セッションターゲット: UDPパケットを送ってきた送信元を動的に記録
        // QGCのUDPLink._sessionTargetsと同じ方式
        data class Target(val addr: InetAddress, val port: Int)
        val sessionTargets = CopyOnWriteArrayList<Target>()

        // 設定で指定された外部GCSを静的ターゲットとして追加
        if (gcsIp.isNotBlank()) {
            try {
                sessionTargets.add(Target(InetAddress.getByName(gcsIp), gcsPort))
                Log.i(TAG, "静的GCSターゲット追加: $gcsIp:$gcsPort")
            } catch (e: Exception) {
                Log.w(TAG, "GCS IPアドレス解決失敗: $gcsIp", e)
            }
        }

        try {
            val socket = DatagramSocket(listenPort).also { mavSocket = it }
            socket.soTimeout = 500

            Log.i(TAG, "MAVLink リレー開始 (:$listenPort → $gcsIp:$gcsPort)")
            updateNotification("MAVLink リレー中 :$listenPort → $gcsIp:$gcsPort")

            val buf = ByteArray(65536)

            while (running.get()) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }

                val senderAddr = packet.address
                val senderPort = packet.port
                val data = buf.copyOf(packet.length)
                val sender = Target(senderAddr, senderPort)

                // 新しい送信元をセッションターゲットに追加
                if (sessionTargets.none { it.addr == senderAddr && it.port == senderPort }) {
                    sessionTargets.add(sender)
                    Log.d(TAG, "新しいMAVLinkノード: $senderAddr:$senderPort")
                }

                // 送信元以外の全ターゲットに転送
                for (target in sessionTargets) {
                    if (target == sender) continue
                    try {
                        socket.send(DatagramPacket(data, data.size, target.addr, target.port))
                    } catch (e: Exception) {
                        Log.w(TAG, "転送失敗 → ${target.addr}:${target.port}")
                    }
                }
            }
            socket.close()
        } catch (e: Exception) {
            Log.e(TAG, "MAVLink リレーエラー", e)
        }

        if (running.get()) {
            Log.w(TAG, "MAVLink リレー異常終了、再起動...")
            Thread.sleep(2000)
            runMavlinkRelay(listenPort, gcsIp, gcsPort)
        }
    }

    // -------------------------------------------------------------------------
    // RTSP TCP プロキシ
    //
    // AirUnit (192.168.0.10:8554) のRTSPストリームを
    // Herelink の全インターフェース (:8554) で再公開する。
    // 外部PCはrtsp://192.168.43.1:8554/... で接続可能になる。
    //
    // 実装: 純粋なTCPバイトリレー。
    // RTSPクライアントがTCPインターリーブモード
    // (Transport: RTP/AVP/TCP;unicast;interleaved=0-1) を使用すれば
    // RTP/RTCPも同一TCPコネクション上で流れるため完全に動作する。
    // QGC(GStreamer)・VLCはデフォルトでTCPを使用する。
    // -------------------------------------------------------------------------

    private fun runRtspProxy(airunitIp: String, rtspPort: Int) {
        try {
            // 0.0.0.0でバインド: Hotspotインターフェースも含む全インターフェース
            val server = ServerSocket(rtspPort, 10, InetAddress.getByName("0.0.0.0"))
                .also { rtspServer = it }

            Log.i(TAG, "RTSPプロキシ開始 (:$rtspPort → $airunitIp:$rtspPort)")

            while (running.get()) {
                server.soTimeout = 1000
                val client = try {
                    server.accept()
                } catch (e: SocketTimeoutException) {
                    continue
                }

                Log.d(TAG, "RTSPクライアント接続: ${client.inetAddress}")
                executor.submit { handleRtspClient(client, airunitIp, rtspPort) }
            }
            server.close()
        } catch (e: Exception) {
            Log.e(TAG, "RTSPプロキシエラー", e)
        }

        if (running.get()) {
            Log.w(TAG, "RTSPプロキシ異常終了、再起動...")
            Thread.sleep(2000)
            runRtspProxy(airunitIp, rtspPort)
        }
    }

    private fun handleRtspClient(clientSocket: Socket, airunitIp: String, rtspPort: Int) {
        var airunitSocket: Socket? = null
        try {
            airunitSocket = Socket(airunitIp, rtspPort)

            val clientIn   = clientSocket.getInputStream()
            val clientOut  = clientSocket.getOutputStream()
            val airunitIn  = airunitSocket.getInputStream()
            val airunitOut = airunitSocket.getOutputStream()

            // 双方向バイトリレーを2スレッドで実行
            val t1 = Thread { relay(clientIn,  airunitOut, "Client→AirUnit") }
            val t2 = Thread { relay(airunitIn, clientOut,  "AirUnit→Client") }
            t1.start()
            t2.start()
            t1.join()
            t2.join()
        } catch (e: Exception) {
            Log.w(TAG, "RTSPセッション終了: ${e.message}")
        } finally {
            clientSocket.runCatching { close() }
            airunitSocket?.runCatching { close() }
        }
    }

    private fun relay(input: InputStream, output: OutputStream, label: String) {
        val buf = ByteArray(4096)
        try {
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (e: Exception) {
            // 接続終了時は正常
            Log.d(TAG, "$label 切断: ${e.message}")
        }
    }

    // -------------------------------------------------------------------------
    // Notification
    // -------------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Herelink Relay",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "MAVLink/RTSPリレーサービス"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Herelink Relay")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    fun updateNotification(status: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }
}

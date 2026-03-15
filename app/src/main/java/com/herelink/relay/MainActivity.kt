package com.herelink.relay

import android.content.Context
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(RelayService.PREF_FILE, Context.MODE_PRIVATE)

        // UI要素の取得
        val etGcsIp      = findViewById<EditText>(R.id.et_gcs_ip)
        val etGcsPort    = findViewById<EditText>(R.id.et_gcs_port)
        val etListenPort = findViewById<EditText>(R.id.et_listen_port)
        val etAirunitIp  = findViewById<EditText>(R.id.et_airunit_ip)
        val etRtspPort   = findViewById<EditText>(R.id.et_rtsp_port)
        val swRtsp       = findViewById<Switch>(R.id.sw_rtsp)
        val btnStart     = findViewById<Button>(R.id.btn_start)
        val btnStop      = findViewById<Button>(R.id.btn_stop)
        val tvStatus     = findViewById<TextView>(R.id.tv_status)

        // 保存済み設定を読み込み
        etGcsIp.setText(prefs.getString(RelayService.PREF_GCS_IP, ""))
        etGcsPort.setText(prefs.getInt(RelayService.PREF_GCS_PORT, RelayService.DEFAULT_GCS_PORT).toString())
        etListenPort.setText(prefs.getInt(RelayService.PREF_LISTEN_PORT, RelayService.DEFAULT_LISTEN_PORT).toString())
        etAirunitIp.setText(prefs.getString(RelayService.PREF_AIRUNIT_IP, RelayService.DEFAULT_AIRUNIT_IP))
        etRtspPort.setText(prefs.getInt(RelayService.PREF_RTSP_PORT, RelayService.DEFAULT_RTSP_PORT).toString())
        swRtsp.isChecked = prefs.getBoolean(RelayService.PREF_RTSP_ENABLE, true)

        btnStart.setOnClickListener {
            // 設定を保存してサービス起動
            prefs.edit()
                .putString(RelayService.PREF_GCS_IP,      etGcsIp.text.toString().trim())
                .putInt(RelayService.PREF_GCS_PORT,        etGcsPort.text.toString().toIntOrNull()    ?: RelayService.DEFAULT_GCS_PORT)
                .putInt(RelayService.PREF_LISTEN_PORT,     etListenPort.text.toString().toIntOrNull() ?: RelayService.DEFAULT_LISTEN_PORT)
                .putString(RelayService.PREF_AIRUNIT_IP,   etAirunitIp.text.toString().trim())
                .putInt(RelayService.PREF_RTSP_PORT,       etRtspPort.text.toString().toIntOrNull()   ?: RelayService.DEFAULT_RTSP_PORT)
                .putBoolean(RelayService.PREF_RTSP_ENABLE, swRtsp.isChecked)
                .apply()

            RelayService.start(this)
            tvStatus.text = "稼働中"
        }

        btnStop.setOnClickListener {
            RelayService.stop(this)
            tvStatus.text = "停止中"
        }

        tvStatus.text = "設定を確認して「開始」を押してください"
    }
}

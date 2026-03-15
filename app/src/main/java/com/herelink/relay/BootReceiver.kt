package com.herelink.relay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 端末起動時にRelayServiceを自動起動するレシーバー。
 * AndroidManifest.xmlで BOOT_COMPLETED / QUICKBOOT_POWERON に登録済み。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            Log.i("BootReceiver", "起動検知: $action → RelayService 開始")
            RelayService.start(context)
        }
    }
}

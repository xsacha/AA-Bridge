package net.easyconn.carman

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.caraalink.service.UsbLinkForegroundService

/**
 * Legacy EasyConnected entry point launched over ADB via:
 *   am start -n net.easyconn.carman.wws/net.easyconn.carman.MainActivity -e m <mode>
 *
 * Logs launch extras, starts the ADB-mode listener service, and forwards to AA-Bridge's UI.
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val mVal = intent?.extras?.get("m")
        val extrasSummary = formatExtras(intent?.extras)
        Log.i(TAG, "onCreate: action=${intent?.action} m=$mVal (${mVal?.javaClass?.simpleName}) extras=$extrasSummary")

        runCatching {
            startForegroundService(
                Intent(this, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_START_ADB_SESSION),
            )
        }.onFailure { e ->
            Log.e(TAG, "onCreate: failed to start UsbLinkForegroundService (${e.javaClass.simpleName})", e)
        }

        runCatching {
            startActivity(
                Intent(this, dev.caraalink.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }.onFailure { e ->
            Log.e(TAG, "onCreate: failed to launch dev.caraalink.MainActivity (${e.javaClass.simpleName})", e)
        }
        finish()
    }

    private fun formatExtras(extras: Bundle?): String {
        if (extras == null || extras.isEmpty) return "null"
        return extras.keySet().joinToString(prefix = "{", postfix = "}") { key ->
            @Suppress("DEPRECATION")
            "$key=${extras.get(key)}"
        }
    }

    companion object {
        private const val TAG = "CarManMainActivity"
    }
}

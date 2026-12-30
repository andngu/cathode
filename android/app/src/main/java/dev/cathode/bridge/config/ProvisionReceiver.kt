package dev.cathode.bridge.config

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Headless TV-friendly provisioning receiver intended exclusively for ADB setup:
 *
 *   adb shell am broadcast -n dev.cathode.bridge/.config.ProvisionReceiver \
 *     -a dev.cathode.bridge.ACTION_PROVISION \
 *     --es host 100.x.y.z --ei port 8765 --es token "<32+ char token>" --ez enable true
 *
 * Optional Goodnight button setup (non-power keycode):
 *   adb shell am broadcast -n dev.cathode.bridge/.config.ProvisionReceiver \
 *     -a dev.cathode.bridge.ACTION_PROVISION --ei goodnight_key_code <KEYCODE>
 *   adb shell am broadcast -n dev.cathode.bridge/.config.ProvisionReceiver \
 *     -a dev.cathode.bridge.ACTION_PROVISION --ez clear_goodnight_key true
 *
 * Protected in AndroidManifest.xml with android.permission.DUMP so third-party apps cannot
 * invoke it. Never logs token plaintext.
 */
class ProvisionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PROVISION) return

        val store = BridgeConfigStore(context)

        if (intent.getBooleanExtra(EXTRA_CLEAR_TOKEN, false)) {
            store.clearTokenAndDisable()
            Log.i(TAG, "Provisioning cleared Bearer token and stopped bridge")
            return
        }

        intent.getStringExtra(EXTRA_HOST)?.let { host ->
            when (val res = store.setBindHost(host)) {
                is BindAddressResult.Valid -> {
                    Log.i(TAG, "Provisioning set bind host=${res.normalizedHost} (${res.category.displayName})")
                }
                is BindAddressResult.Invalid -> {
                    Log.w(TAG, "Provisioning rejected invalid bind host: ${res.reason}")
                    return
                }
            }
        }

        if (intent.hasExtra(EXTRA_PORT)) {
            val port = intent.getIntExtra(EXTRA_PORT, -1)
            if (!store.setPort(port)) {
                Log.w(TAG, "Provisioning rejected invalid port: $port")
                return
            }
            Log.i(TAG, "Provisioning set port=$port")
        }

        if (intent.getBooleanExtra(EXTRA_GENERATE_TOKEN, false)) {
            val generated = store.generateAndStoreToken()
            Log.i(TAG, "Provisioning generated Bearer token (${TokenGenerator.fingerprint(generated)})")
        } else {
            intent.getStringExtra(EXTRA_TOKEN)?.let { token ->
                val err = store.setToken(token)
                if (err != null) {
                    Log.w(TAG, "Provisioning rejected Bearer token: $err")
                    return
                }
                Log.i(TAG, "Provisioning stored Bearer token (${TokenGenerator.fingerprint(token)})")
            }
        }

        if (intent.getBooleanExtra(EXTRA_CLEAR_GOODNIGHT_KEY, false)) {
            store.setGoodnightKeyCode(null)
            Log.i(TAG, "Provisioning cleared Goodnight key")
        } else if (intent.hasExtra(EXTRA_GOODNIGHT_KEY_CODE)) {
            val keyCode = intent.getIntExtra(EXTRA_GOODNIGHT_KEY_CODE, -1)
            val err = store.setGoodnightKeyCode(keyCode)
            if (err != null) {
                Log.w(TAG, "Provisioning rejected Goodnight key code: $err")
                return
            }
            Log.i(TAG, "Provisioning configured Goodnight key code=$keyCode")
        }

        if (intent.hasExtra(EXTRA_ENABLE)) {
            val enable = intent.getBooleanExtra(EXTRA_ENABLE, false)
            val err = store.setEnabled(enable)
            if (err != null) {
                Log.w(TAG, "Provisioning could not enable bridge: $err")
            } else {
                Log.i(TAG, "Provisioning set enabled=$enable")
            }
        }
    }

    companion object {
        private const val TAG = "ProvisionReceiver"
        const val ACTION_PROVISION = "dev.cathode.bridge.ACTION_PROVISION"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_GENERATE_TOKEN = "generate_token"
        const val EXTRA_ENABLE = "enable"
        const val EXTRA_CLEAR_TOKEN = "clear_token"
        const val EXTRA_GOODNIGHT_KEY_CODE = "goodnight_key_code"
        const val EXTRA_CLEAR_GOODNIGHT_KEY = "clear_goodnight_key"
    }
}

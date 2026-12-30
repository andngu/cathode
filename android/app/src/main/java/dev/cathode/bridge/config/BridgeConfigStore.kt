package dev.cathode.bridge.config

import android.content.Context
import dev.cathode.bridge.accessibility.GoodnightKeyPolicy
import dev.cathode.bridge.runtime.BridgeRuntime

class BridgeConfigStore(
    context: Context,
    private val tokenStore: TokenStore = KeystoreTokenStore(context),
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadConfig(): BridgeConfig {
        val rawHost = prefs.getString(KEY_BIND_HOST, BindAddressValidator.DEFAULT_HOST)
            ?: BindAddressValidator.DEFAULT_HOST
        val validatedHost = when (val result = BindAddressValidator.validateHost(rawHost)) {
            is BindAddressResult.Valid -> result.normalizedHost
            is BindAddressResult.Invalid -> BindAddressValidator.DEFAULT_HOST
        }
        val rawPort = prefs.getInt(KEY_PORT, BindAddressValidator.DEFAULT_PORT)
        val port = if (BindAddressValidator.isValidPort(rawPort)) {
            rawPort
        } else {
            BindAddressValidator.DEFAULT_PORT
        }
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        val token = tokenStore.getToken()
        val hasValidToken = token != null && TokenGenerator.validate(token) == null
        val rawGoodnightKeyCode = prefs.getInt(KEY_GOODNIGHT_KEY_CODE, 0)
        val goodnightKeyCode = rawGoodnightKeyCode.takeIf {
            GoodnightKeyPolicy.validateKeyCode(it) == null
        }

        return BridgeConfig(
            bindHost = validatedHost,
            port = port,
            enabled = enabled && hasValidToken,
            hasToken = hasValidToken,
            goodnightKeyCode = goodnightKeyCode,
        )
    }

    @Synchronized
    fun loadToken(): String? {
        val token = tokenStore.getToken() ?: return null
        return if (TokenGenerator.validate(token) == null) token else null
    }

    @Synchronized
    fun setBindHost(host: String): BindAddressResult {
        val result = BindAddressValidator.validateHost(host)
        if (result is BindAddressResult.Valid) {
            prefs.edit().putString(KEY_BIND_HOST, result.normalizedHost).apply()
            BridgeRuntime.notifyConfigChanged()
        }
        return result
    }

    @Synchronized
    fun setPort(port: Int): Boolean {
        if (!BindAddressValidator.isValidPort(port)) return false
        prefs.edit().putInt(KEY_PORT, port).apply()
        BridgeRuntime.notifyConfigChanged()
        return true
    }

    @Synchronized
    fun setToken(token: String): String? {
        val error = TokenGenerator.validate(token)
        if (error != null) return error
        tokenStore.setToken(token)
        BridgeRuntime.notifyConfigChanged()
        return null
    }

    @Synchronized
    fun generateAndStoreToken(): String {
        val token = TokenGenerator.generate()
        tokenStore.setToken(token)
        BridgeRuntime.notifyConfigChanged()
        return token
    }

    @Synchronized
    fun clearTokenAndDisable() {
        tokenStore.clearToken()
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        BridgeRuntime.notifyConfigChanged()
    }

    @Synchronized
    fun setGoodnightKeyCode(keyCode: Int?): String? {
        if (keyCode == null) {
            prefs.edit().remove(KEY_GOODNIGHT_KEY_CODE).apply()
            BridgeRuntime.notifyConfigChanged()
            return null
        }
        val error = GoodnightKeyPolicy.validateKeyCode(keyCode)
        if (error != null) return error
        prefs.edit().putInt(KEY_GOODNIGHT_KEY_CODE, keyCode).apply()
        BridgeRuntime.notifyConfigChanged()
        return null
    }

    @Synchronized
    fun setEnabled(enabled: Boolean): String? {
        if (enabled) {
            val current = loadConfig().copy(enabled = true)
            val err = current.validationError()
            if (err != null) return err
        }
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        BridgeRuntime.notifyConfigChanged()
        return null
    }

    companion object {
        private const val PREFS_NAME = "cathode_bridge_config"
        private const val KEY_BIND_HOST = "bind_host"
        private const val KEY_PORT = "port"
        private const val KEY_ENABLED = "server_enabled"
        private const val KEY_GOODNIGHT_KEY_CODE = "goodnight_key_code"
    }
}

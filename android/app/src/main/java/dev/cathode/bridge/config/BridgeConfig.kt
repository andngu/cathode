package dev.cathode.bridge.config

data class BridgeConfig(
    val bindHost: String = BindAddressValidator.DEFAULT_HOST,
    val port: Int = BindAddressValidator.DEFAULT_PORT,
    val enabled: Boolean = false,
    val hasToken: Boolean = false,
    val goodnightKeyCode: Int? = null,
) {
    fun validationError(): String? {
        if (!hasToken) {
            return "Bearer token is not configured"
        }
        when (val hostResult = BindAddressValidator.validateHost(bindHost)) {
            is BindAddressResult.Invalid -> return hostResult.reason
            is BindAddressResult.Valid -> Unit
        }
        if (!BindAddressValidator.isValidPort(port)) {
            return "Port must be between ${BindAddressValidator.MIN_PORT} and ${BindAddressValidator.MAX_PORT}"
        }
        return null
    }

    fun isReadyToServe(): Boolean = enabled && validationError() == null

    fun endpointDisplayUrl(): String {
        val hostPart = if (bindHost.contains(':')) "[$bindHost]" else bindHost
        return "http://$hostPart:$port"
    }
}

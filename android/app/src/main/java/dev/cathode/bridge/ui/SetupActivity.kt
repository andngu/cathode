package dev.cathode.bridge.ui

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.cathode.bridge.R
import dev.cathode.bridge.config.BindAddressResult
import dev.cathode.bridge.config.BindAddressValidator
import dev.cathode.bridge.config.BridgeConfigStore
import dev.cathode.bridge.config.DiscoveredAddress
import dev.cathode.bridge.config.NetworkInterfaceDiscoverer
import dev.cathode.bridge.config.TokenGenerator
import dev.cathode.bridge.runtime.BridgeRuntime
import dev.cathode.bridge.runtime.BridgeRuntimeState
import dev.cathode.bridge.runtime.ServerState
import kotlinx.coroutines.launch

/**
 * 10-foot D-pad-navigable TV setup interface for Cathode Bridge on Google TV (Onn 4K Pro).
 *
 * Allows full provisioning with only a TV remote (no keyboard required):
 * - Open Android Accessibility Settings to enable Cathode TV Bridge
 * - Choose an explicit local Tailscale, private LAN, or loopback IP address
 * - Adjust port without text input
 * - Generate, temporarily reveal, or revoke the Keystore-backed Bearer token
 * - Start or stop the authenticated HTTP/WebSocket bridge server
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var configStore: BridgeConfigStore

    private lateinit var a11yStatusView: TextView
    private lateinit var serverStatusView: TextView
    private lateinit var endpointSummaryView: TextView
    private lateinit var tokenStatusView: TextView
    private lateinit var feedbackView: TextView
    private lateinit var toggleServerButton: Button
    private lateinit var revealTokenButton: Button
    private lateinit var interfaceListContainer: LinearLayout
    private lateinit var portLabelView: TextView

    private var tokenRevealed: Boolean = false
    private var latestRuntimeState: BridgeRuntimeState = BridgeRuntime.state.value

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Provisioning can display the inspection credential.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        configStore = BridgeConfigStore(applicationContext)

        setContentView(buildTvLayout())
        refreshInterfaceButtons()
        refreshUi()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BridgeRuntime.state.collect { state ->
                    latestRuntimeState = state
                    refreshUi()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshInterfaceButtons()
        refreshUi()
    }

    override fun onStop() {
        super.onStop()
        // Never leave the plaintext Bearer token displayed if the user leaves setup.
        if (tokenRevealed) {
            tokenRevealed = false
            refreshUi()
        }
    }

    private fun buildTvLayout(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(color(R.color.bg_primary))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(32), dp(48), dp(48))
        }

        root.addView(
            makeText(
                text = "Cathode Bridge — Android TV Setup",
                sizeSp = 26f,
                colorRes = R.color.text_primary,
                bold = true,
            ),
        )
        root.addView(
            makeText(
                text = "Authenticated local accessibility bridge for Cathode (Private LAN / Tailscale / Loopback only)",
                sizeSp = 14f,
                colorRes = R.color.text_secondary,
                topMarginDp = 4,
            ),
        )

        // Status Card
        val statusCard = makeCard().apply {
            a11yStatusView = makeText("", 16f, R.color.text_primary, bold = true)
            serverStatusView = makeText("", 16f, R.color.text_primary, topMarginDp = 6)
            endpointSummaryView = makeText("", 14f, R.color.text_secondary, topMarginDp = 6, monospace = true)
            feedbackView = makeText("", 14f, R.color.accent_warn, topMarginDp = 8)
            addView(a11yStatusView)
            addView(serverStatusView)
            addView(endpointSummaryView)
            addView(feedbackView)
        }
        root.addView(statusCard)

        // Primary Controls Row
        val primaryRow = makeButtonRow()
        toggleServerButton = makeTvButton(getString(R.string.start_bridge)) {
            val current = configStore.loadConfig()
            val targetEnabled = !current.enabled
            val err = configStore.setEnabled(targetEnabled)
            if (err != null) {
                showFeedback(err, isError = true)
            } else {
                showFeedback(
                    if (targetEnabled) "Bridge enabled; reconciling listener..." else "Bridge stopped",
                    isError = false,
                )
            }
            refreshUi()
        }
        val a11yButton = makeTvButton("Accessibility Settings") {
            openAccessibilitySettings()
        }
        primaryRow.addView(toggleServerButton)
        primaryRow.addView(a11yButton)
        root.addView(primaryRow)

        // Bearer Token Card
        val tokenCard = makeCard().apply {
            addView(makeText("Bearer Token (Android Keystore AES-256-GCM)", 17f, R.color.text_primary, bold = true))
            tokenStatusView = makeText("", 15f, R.color.text_secondary, topMarginDp = 6, monospace = true)
            addView(tokenStatusView)

            val tokenRow = makeButtonRow(topMarginDp = 12)
            val generateButton = makeTvButton("Generate New Token") {
                configStore.generateAndStoreToken()
                tokenRevealed = true
                showFeedback("Generated new 256-bit Bearer token. Copy it into Cathode, then hide.", isError = false)
                refreshUi()
            }
            revealTokenButton = makeTvButton(getString(R.string.reveal_token)) {
                if (configStore.loadToken() == null) {
                    showFeedback("No token configured yet. Generate a token first.", isError = true)
                } else {
                    tokenRevealed = !tokenRevealed
                    refreshUi()
                }
            }
            val revokeButton = makeTvButton("Revoke Token & Stop") {
                tokenRevealed = false
                configStore.clearTokenAndDisable()
                showFeedback("Token revoked and bridge stopped.", isError = false)
                refreshUi()
            }
            tokenRow.addView(generateButton)
            tokenRow.addView(revealTokenButton)
            tokenRow.addView(revokeButton)
            addView(tokenRow)
        }
        root.addView(tokenCard)

        // Network Bind Address Card
        val networkCard = makeCard().apply {
            addView(
                makeText(
                    "Explicit Bind Address (Wildcard 0.0.0.0 and Public IPs Blocked)",
                    17f,
                    R.color.text_primary,
                    bold = true,
                ),
            )
            addView(
                makeText(
                    "Select a Tailscale (100.64.0.0/10), Private LAN (RFC 1918), or Loopback (127.0.0.1) address:",
                    13f,
                    R.color.text_secondary,
                    topMarginDp = 4,
                ),
            )

            interfaceListContainer = LinearLayout(this@SetupActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            addView(interfaceListContainer)

            val refreshRow = makeButtonRow(topMarginDp = 10)
            refreshRow.addView(
                makeTvButton("Refresh Interfaces") {
                    refreshInterfaceButtons()
                    showFeedback("Refreshed local network interfaces.", isError = false)
                    refreshUi()
                },
            )
            addView(refreshRow)
        }
        root.addView(networkCard)

        // Port Card
        val portCard = makeCard().apply {
            addView(makeText("Listener Port (${BindAddressValidator.MIN_PORT}–${BindAddressValidator.MAX_PORT})", 17f, R.color.text_primary, bold = true))
            portLabelView = makeText("", 15f, R.color.text_secondary, topMarginDp = 4, monospace = true)
            addView(portLabelView)

            val portRow = makeButtonRow(topMarginDp = 10)
            portRow.addView(makeTvButton("-1") { adjustPort(-1) })
            portRow.addView(makeTvButton("+1") { adjustPort(1) })
            portRow.addView(makeTvButton("8765 (Default)") { setExactPort(8765) })
            portRow.addView(makeTvButton("8766") { setExactPort(8766) })
            portRow.addView(makeTvButton("9100") { setExactPort(9100) })
            addView(portRow)
        }
        root.addView(portCard)

        // ADB Provisioning Hint
        val adbCard = makeCard().apply {
            addView(makeText("Headless ADB Provisioning (Optional)", 15f, R.color.text_primary, bold = true))
            addView(
                makeText(
                    "adb shell am broadcast -n dev.cathode.bridge/.config.ProvisionReceiver " +
                        "-a dev.cathode.bridge.ACTION_PROVISION --es host <LAN_OR_TAILSCALE_IP> " +
                        "--ei port 8765 --es token <32+_CHAR_SECRET> --ez enable true",
                    12f,
                    R.color.text_secondary,
                    topMarginDp = 6,
                    monospace = true,
                ),
            )
        }
        root.addView(adbCard)

        scroll.addView(root)
        return scroll
    }

    private fun refreshInterfaceButtons() {
        interfaceListContainer.removeAllViews()
        val addresses: List<DiscoveredAddress> = NetworkInterfaceDiscoverer.discoverAllowedAddresses()
        val currentHost = configStore.loadConfig().bindHost

        for (addr in addresses) {
            val selectedPrefix = if (addr.host == currentHost) "● " else "○ "
            val btn = makeTvButton(
                label = "$selectedPrefix${addr.displayLabel()}",
                fullWidth = true,
            ) {
                when (val result = configStore.setBindHost(addr.host)) {
                    is BindAddressResult.Valid -> {
                        showFeedback(
                            "Bind address set to ${result.normalizedHost} (${result.category.displayName})",
                            isError = false,
                        )
                        refreshInterfaceButtons()
                        refreshUi()
                    }
                    is BindAddressResult.Invalid -> {
                        showFeedback(result.reason, isError = true)
                    }
                }
            }
            interfaceListContainer.addView(btn)
        }
    }

    private fun refreshUi() {
        val config = configStore.loadConfig()
        val token = configStore.loadToken()

        if (latestRuntimeState.accessibilityConnected) {
            a11yStatusView.text = getString(R.string.a11y_connected)
            a11yStatusView.setTextColor(color(R.color.accent_ok))
        } else {
            a11yStatusView.text = getString(R.string.a11y_disabled)
            a11yStatusView.setTextColor(color(R.color.accent_warn))
        }

        when (val srv = latestRuntimeState.serverState) {
            is ServerState.Running -> {
                serverStatusView.text =
                    getString(R.string.server_running, formatHost(srv.host), srv.port, latestRuntimeState.activeWsClients)
                serverStatusView.setTextColor(color(R.color.accent_ok))
            }
            is ServerState.WaitingForInterface -> {
                serverStatusView.text =
                    getString(R.string.server_waiting, formatHost(srv.host), srv.port)
                serverStatusView.setTextColor(color(R.color.accent_warn))
            }
            is ServerState.Error -> {
                serverStatusView.text = getString(R.string.server_error, srv.message)
                serverStatusView.setTextColor(color(R.color.accent_err))
            }
            is ServerState.Stopped -> {
                serverStatusView.text = getString(R.string.server_stopped, srv.reason)
                serverStatusView.setTextColor(color(R.color.text_secondary))
            }
        }

        endpointSummaryView.text = getString(
            if (config.enabled) R.string.endpoint_enabled else R.string.endpoint_disabled,
            config.endpointDisplayUrl(),
        )

        toggleServerButton.text = if (config.enabled) getString(R.string.stop_bridge) else getString(R.string.start_bridge)
        portLabelView.text = getString(R.string.current_port, config.port)

        if (token == null) {
            tokenStatusView.text = getString(R.string.token_missing)
            revealTokenButton.text = getString(R.string.reveal_token)
        } else {
            val fp = TokenGenerator.fingerprint(token)
            if (tokenRevealed) {
                val chunked = token.chunked(4).joinToString(" ")
                tokenStatusView.text = getString(R.string.token_visible, fp, chunked, token)
                revealTokenButton.text = getString(R.string.hide_token)
            } else {
                tokenStatusView.text = getString(R.string.token_masked, fp, TokenGenerator.masked(token))
                revealTokenButton.text = getString(R.string.reveal_token)
            }
        }
    }

    private fun adjustPort(delta: Int) {
        val next = (configStore.loadConfig().port + delta)
            .coerceIn(BindAddressValidator.MIN_PORT, BindAddressValidator.MAX_PORT)
        setExactPort(next)
    }

    private fun setExactPort(port: Int) {
        if (configStore.setPort(port)) {
            showFeedback("Port set to $port", isError = false)
            refreshUi()
        } else {
            showFeedback("Invalid port: $port", isError = true)
        }
    }

    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                showFeedback("Could not open system settings on this device.", isError = true)
            }
        }
    }

    private fun showFeedback(message: String, isError: Boolean) {
        feedbackView.text = message
        feedbackView.setTextColor(color(if (isError) R.color.accent_err else R.color.accent_ok))
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(this@SetupActivity, R.drawable.tv_card_bg)
        setPadding(dp(20), dp(16), dp(20), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(16)
        }
    }

    private fun makeButtonRow(topMarginDp: Int = 16): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(topMarginDp)
        }
    }

    private fun makeTvButton(
        label: String,
        fullWidth: Boolean = false,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        isFocusableInTouchMode = false
        setTextColor(color(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = if (fullWidth) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
        background = ContextCompat.getDrawable(this@SetupActivity, R.drawable.tv_button_bg)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            if (fullWidth) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (fullWidth) {
                bottomMargin = dp(8)
            } else {
                marginEnd = dp(12)
            }
        }
        setOnClickListener { onClick() }
    }

    private fun makeText(
        text: String,
        sizeSp: Float,
        colorRes: Int,
        bold: Boolean = false,
        monospace: Boolean = false,
        topMarginDp: Int = 0,
    ): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color(colorRes))
        typeface = when {
            monospace && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            monospace -> Typeface.MONOSPACE
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
        if (topMarginDp > 0) {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(topMarginDp)
            }
        }
    }

    private fun formatHost(host: String): String = if (host.contains(':')) "[$host]" else host

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
}

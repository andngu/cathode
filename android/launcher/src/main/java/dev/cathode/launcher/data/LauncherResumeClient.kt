package dev.cathode.launcher.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dev.cathode.launcher.model.LauncherFeedParser

/**
 * Sends a signature-protected explicit broadcast to dev.cathode.bridge's LauncherResumeReceiver
 * carrying only the stored card id. The Bridge resolves uri/macro/package from its private feed.
 */
object LauncherResumeClient {
    const val BRIDGE_PACKAGE = "dev.cathode.bridge"
    const val BRIDGE_RECEIVER_CLASS = "dev.cathode.bridge.launcher.LauncherResumeReceiver"
    const val ACTION_RESUME = "dev.cathode.bridge.ACTION_LAUNCHER_RESUME"
    const val EXTRA_CARD_ID = "card_id"
    const val PERMISSION = "dev.cathode.bridge.permission.LAUNCHER_RESUME"

    sealed class Outcome {
        data object Sent : Outcome()
        data object InvalidId : Outcome()
        data object BridgeUnavailable : Outcome()
        data object SignatureMismatch : Outcome()
    }

    fun buildIntent(cardId: String): Intent? {
        if (!LauncherFeedParser.ID_REGEX.matches(cardId)) return null
        return Intent(ACTION_RESUME).apply {
            component = ComponentName(BRIDGE_PACKAGE, BRIDGE_RECEIVER_CLASS)
            setPackage(BRIDGE_PACKAGE)
            putExtra(EXTRA_CARD_ID, cardId)
        }
    }

    @Suppress("DEPRECATION")
    fun sendResume(context: Context, cardId: String): Outcome {
        val intent = buildIntent(cardId) ?: return Outcome.InvalidId
        val pm = context.packageManager

        val signatureStatus = pm.checkSignatures(context.packageName, BRIDGE_PACKAGE)
        if (signatureStatus == PackageManager.SIGNATURE_UNKNOWN_PACKAGE) {
            return Outcome.BridgeUnavailable
        }
        if (signatureStatus != PackageManager.SIGNATURE_MATCH) {
            return Outcome.SignatureMismatch
        }

        val receivers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            pm.queryBroadcastReceivers(intent, 0)
        }
        if (receivers.isEmpty()) {
            return Outcome.BridgeUnavailable
        }

        return try {
            context.sendBroadcast(intent)
            Outcome.Sent
        } catch (_: SecurityException) {
            Outcome.SignatureMismatch
        }
    }
}

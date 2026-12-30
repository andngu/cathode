package dev.cathode.bridge.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import dev.cathode.bridge.R
import dev.cathode.bridge.accessibility.IntentLauncher
import dev.cathode.bridge.model.IntentRequestDto

/**
 * Trusted local IPC from dev.cathode.launcher. Protected in the manifest by the
 * signature-level permission [PERMISSION]: only apps signed with the Bridge's key can send to it.
 * The only accepted input is a stored card id; uri/macro/package always come from the on-disk feed.
 */
class LauncherResumeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESUME) return
        val id = intent.getStringExtra(EXTRA_CARD_ID)
        if (id == null || !LauncherFeedValidator.ID_REGEX.matches(id)) return
        val card = (LauncherFeedStore.instance ?: LauncherFeedStore.init(context.applicationContext.filesDir))
            .current()?.findCard(id)
        val bridgePkg = context.packageName
        val outcome = LauncherResume.resume(
            card = card,
            tryView = { uri, pkg ->
                IntentLauncher.launchIntent(
                    context.applicationContext,
                    IntentRequestDto(uri = uri, packageName = pkg, action = "VIEW"),
                    bridgePkg,
                ).ok
            },
            publishMacro = { card != null && LauncherBackendRegistry.backend?.publishLauncherResume(card) == true },
            launchPackage = { pkg -> IntentLauncher.launchPackage(context.applicationContext, pkg, bridgePkg) },
        )
        if (outcome == ResumeOutcome.FAILED || outcome == ResumeOutcome.UNKNOWN_CARD ||
            outcome == ResumeOutcome.NOT_AVAILABLE
        ) {
            Toast.makeText(context, R.string.launcher_resume_failed, Toast.LENGTH_SHORT).show()
        }
        Log.i(TAG, "resume outcome=$outcome")
    }

    companion object {
        private const val TAG = "CathodeLauncherResume"
        const val ACTION_RESUME = "dev.cathode.bridge.ACTION_LAUNCHER_RESUME"
        const val EXTRA_CARD_ID = "card_id"
        const val PERMISSION = "dev.cathode.bridge.permission.LAUNCHER_RESUME"
    }
}

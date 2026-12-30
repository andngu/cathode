package dev.cathode.bridge.launcher

import dev.cathode.bridge.server.BridgeBackend

/** Process-local handle so the resume receiver can reach the running backend (set by BridgeHttpServer). */
object LauncherBackendRegistry {
    @Volatile
    var backend: BridgeBackend? = null
}

enum class ResumeOutcome { VIEW, MACRO_EVENT, PACKAGE, NOT_AVAILABLE, UNKNOWN_CARD, FAILED }

/**
 * Resume planning with injected side effects (unit-testable). Order:
 * 1. direct VIEW deep link (via IntentLauncher), 2. launcher.resume event carrying the stored macro,
 * 3. plain package launch. Unreleased calendar cards never run anything.
 */
object LauncherResume {
    const val EVENT_TYPE = "launcher.resume"

    fun resume(
        card: LauncherCard?,
        tryView: (uri: String, pkg: String?) -> Boolean,
        publishMacro: (macro: String) -> Boolean,
        launchPackage: (pkg: String) -> Boolean,
    ): ResumeOutcome {
        if (card == null) return ResumeOutcome.UNKNOWN_CARD
        if (!card.available) return ResumeOutcome.NOT_AVAILABLE
        card.uri?.let { if (tryView(it, card.packageName)) return ResumeOutcome.VIEW }
        card.macro?.let { if (publishMacro(it)) return ResumeOutcome.MACRO_EVENT }
        card.packageName?.let { if (launchPackage(it)) return ResumeOutcome.PACKAGE }
        return ResumeOutcome.FAILED
    }
}

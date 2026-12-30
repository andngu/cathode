package dev.cathode.bridge.accessibility

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.cathode.bridge.model.AppInfoDto
import dev.cathode.bridge.model.IntentRequestDto
import dev.cathode.bridge.model.IntentResponseDto
import dev.cathode.bridge.server.BridgeHttpServer
import java.util.Locale

/**
 * Discovers launchable Android TV apps and their supported deep-link schemes, and validates/fires
 * direct Android intents without ever exposing the Bridge's own package or dangerous URI schemes.
 */
object IntentLauncher {

    private const val TAG = "CathodeIntentLauncher"
    private const val MAX_URI_LENGTH = 2048
    private const val MAX_EXTRAS = 8
    private const val MAX_EXTRA_VALUE_LENGTH = 256
    private const val FRAMEWORK_STUBS_PACKAGE = "com.android.tv.frameworkpackagestubs"
    private const val ACTION_MEDIA_PLAY_FROM_SEARCH = "android.media.action.MEDIA_PLAY_FROM_SEARCH"

    private val ALLOWED_ACTIONS = mapOf(
        "VIEW" to Intent.ACTION_VIEW,
        "SEARCH" to Intent.ACTION_SEARCH,
        "MEDIA_SEARCH" to ACTION_MEDIA_PLAY_FROM_SEARCH,
        "MAIN" to Intent.ACTION_MAIN,
    )

    private val BLOCKED_SCHEMES = setOf(
        "file",
        "content",
        "intent",
        "android-app",
        "package",
        "javascript",
        "data",
        "tel",
        "sms",
        "smsto",
        "mailto",
        "voicemail",
        "blob",
        "about",
    )

    private val SCHEME_REGEX = Regex("^[a-z][a-z0-9+.-]{1,31}$")
    private val EXTRA_KEY_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")

    private val PROBE_URIS = listOf(
        "nuvio" to "nuvio://open",
        "stremio" to "stremio://board",
        "https" to "https://tv.apple.com/",
        "spotify" to "spotify:home",
        "https" to "https://open.spotify.com/",
        "market" to "market://details?id=dev.cathode.probe",
        "https" to "https://www.youtube.com/",
        "plex" to "plex://",
    )

    sealed class ValidationResult {
        data class Valid(
            val normalizedAction: String,
            val uri: String?,
            val packageName: String?,
            val extras: Map<String, String>,
        ) : ValidationResult()

        data class Invalid(val error: String) : ValidationResult()
    }

    fun validateRequest(req: IntentRequestDto, bridgePackageName: String): ValidationResult {
        val actionKey = req.action.trim().uppercase(Locale.ROOT)
        if (actionKey !in ALLOWED_ACTIONS) {
            return ValidationResult.Invalid("invalid_action")
        }

        val pkg = req.packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (pkg != null) {
            if (pkg.length > 256 || !BridgeHttpServer.PACKAGE_NAME_REGEX.matches(pkg)) {
                return ValidationResult.Invalid("invalid_package")
            }
            if (pkg == bridgePackageName) {
                return ValidationResult.Invalid("forbidden_package")
            }
        }

        val uri = req.uri?.trim()?.takeIf { it.isNotEmpty() }
        if (actionKey == "VIEW" && uri == null) {
            return ValidationResult.Invalid("missing_uri")
        }
        if (uri != null) {
            if (uri.length > MAX_URI_LENGTH) {
                return ValidationResult.Invalid("invalid_uri")
            }
            if (uri.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
                return ValidationResult.Invalid("invalid_uri")
            }
            val colon = uri.indexOf(':')
            if (colon <= 0) {
                return ValidationResult.Invalid("invalid_uri")
            }
            val scheme = uri.substring(0, colon).lowercase(Locale.ROOT)
            if (scheme in BLOCKED_SCHEMES || !SCHEME_REGEX.matches(scheme)) {
                return ValidationResult.Invalid("forbidden_scheme")
            }
        }

        if (req.extras.size > MAX_EXTRAS) {
            return ValidationResult.Invalid("invalid_extras")
        }
        for ((k, v) in req.extras) {
            if (!EXTRA_KEY_REGEX.matches(k) || v.length > MAX_EXTRA_VALUE_LENGTH) {
                return ValidationResult.Invalid("invalid_extras")
            }
        }

        return ValidationResult.Valid(
            normalizedAction = actionKey,
            uri = uri,
            packageName = pkg,
            extras = req.extras,
        )
    }

    fun listApps(
        pm: PackageManager,
        bridgePackageName: String,
        includeAll: Boolean,
    ): List<AppInfoDto> {
        val byPackage = LinkedHashMap<String, Triple<String, Boolean, MutableSet<String>>>()

        val leanbackIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        for (info in queryActivities(pm, leanbackIntent, 0)) {
            val ai = info.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (pkg == bridgePackageName || pkg == FRAMEWORK_STUBS_PACKAGE) continue
            if (!byPackage.containsKey(pkg)) {
                byPackage[pkg] = Triple(safeLabel(pm, info, pkg), true, sortedSetOf())
            }
        }

        if (includeAll) {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (info in queryActivities(pm, launcherIntent, 0)) {
                val ai = info.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == bridgePackageName || pkg == FRAMEWORK_STUBS_PACKAGE) continue
                if (!byPackage.containsKey(pkg)) {
                    byPackage[pkg] = Triple(safeLabel(pm, info, pkg), false, sortedSetOf())
                }
            }
        }

        for ((scheme, probeUri) in PROBE_URIS) {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse(probeUri)).addCategory(Intent.CATEGORY_BROWSABLE)
            for (info in queryActivities(pm, probe, PackageManager.MATCH_DEFAULT_ONLY)) {
                val ai = info.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == bridgePackageName || pkg == FRAMEWORK_STUBS_PACKAGE) continue
                byPackage[pkg]?.third?.add(scheme)
            }
        }

        return byPackage.entries
            .map { (pkg, entry) ->
                AppInfoDto(
                    packageName = pkg,
                    label = entry.first,
                    leanback = entry.second,
                    schemes = entry.third.toList(),
                )
            }
            .sortedWith(
                compareBy<AppInfoDto>(
                    { if (it.leanback) 0 else 1 },
                    { it.label.lowercase(Locale.ROOT) },
                    { it.packageName },
                ),
            )
    }

    fun launchIntent(
        context: Context,
        req: IntentRequestDto,
        bridgePackageName: String,
    ): IntentResponseDto {
        val valid = when (val result = validateRequest(req, bridgePackageName)) {
            is ValidationResult.Valid -> result
            is ValidationResult.Invalid -> return IntentResponseDto(ok = false, error = result.error)
        }

        val androidAction = ALLOWED_ACTIONS[valid.normalizedAction]
            ?: return IntentResponseDto(ok = false, error = "invalid_action")
        val intent = Intent(androidAction)
        if (valid.uri != null) {
            intent.data = Uri.parse(valid.uri)
            if (valid.normalizedAction == "VIEW") {
                intent.addCategory(Intent.CATEGORY_BROWSABLE)
            }
        }
        if (valid.packageName != null) {
            intent.setPackage(valid.packageName)
        }
        for ((k, v) in valid.extras) {
            intent.putExtra(k, v)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        val pm = context.packageManager
        val rawMatches = queryActivities(pm, intent, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { info ->
                val pkg = info.activityInfo?.packageName ?: return@filter false
                pkg != bridgePackageName && pkg != FRAMEWORK_STUBS_PACKAGE
            }

        val seenPackages = LinkedHashSet<String>()
        var firstResolved: ResolveInfo? = null
        for (info in rawMatches) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (firstResolved == null) firstResolved = info
            seenPackages.add(pkg)
        }

        if (firstResolved == null) {
            return IntentResponseDto(ok = false, error = "no_matching_activity")
        }

        val resolvedPkg = firstResolved.activityInfo.packageName
        val resolvedAct = firstResolved.activityInfo.name
        val candidates = seenPackages.toList()

        if (req.dryRun) {
            return IntentResponseDto(
                ok = true,
                resolvedPackage = resolvedPkg,
                resolvedActivity = resolvedAct,
                candidates = candidates,
            )
        }

        return try {
            intent.setPackage(resolvedPkg)
            val opts = ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle()
            context.startActivity(intent, opts)
            IntentResponseDto(
                ok = true,
                resolvedPackage = resolvedPkg,
                resolvedActivity = resolvedAct,
                candidates = candidates,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch intent ${valid.normalizedAction} ${valid.uri}: ${e.message}")
            IntentResponseDto(
                ok = false,
                resolvedPackage = resolvedPkg,
                resolvedActivity = resolvedAct,
                candidates = candidates,
                error = "launch_failed",
            )
        }
    }

    /** Launches an installed app's leanback (or regular) launcher activity. Never the Bridge itself. */
    fun launchPackage(context: Context, packageName: String, bridgePackageName: String): Boolean {
        if (packageName == bridgePackageName || !BridgeHttpServer.PACKAGE_NAME_REGEX.matches(packageName)) return false
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(intent, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle())
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch package $packageName: ${e.message}")
            false
        }
    }

    private fun safeLabel(pm: PackageManager, info: ResolveInfo, fallback: String): String {
        val loaded = try {
            info.loadLabel(pm)?.toString()?.trim()
        } catch (_: Exception) {
            null
        }
        return if (!loaded.isNullOrEmpty()) loaded else fallback
    }

    @Suppress("DEPRECATION")
    private fun queryActivities(pm: PackageManager, intent: Intent, flags: Int): List<ResolveInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            pm.queryIntentActivities(intent, flags)
        }
    }
}

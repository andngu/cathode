package dev.cathode.launcher.data

import android.content.Context
import android.content.SharedPreferences

class PinStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<String> {
        if (!prefs.contains(KEY_PINNED_PACKAGES)) {
            return LauncherCatalog.DEFAULT_PINNED_PACKAGES
        }
        val raw = prefs.getString(KEY_PINNED_PACKAGES, "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split(',').mapNotNull { entry ->
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) null else trimmed
        }
    }

    fun save(pinnedPackages: List<String>) {
        prefs.edit()
            .putString(KEY_PINNED_PACKAGES, pinnedPackages.joinToString(","))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "cathode_launcher_prefs"
        private const val KEY_PINNED_PACKAGES = "pinned_packages"
    }
}

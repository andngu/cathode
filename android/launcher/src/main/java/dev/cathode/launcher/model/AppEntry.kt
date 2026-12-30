package dev.cathode.launcher.model

import android.graphics.Bitmap

data class RawApp(
    val packageName: String,
    val activityName: String,
    val label: String,
)

data class CatalogItem(
    val packageName: String,
    val activityName: String?,
    val label: String,
    val isInstalled: Boolean,
    val isPinned: Boolean,
)

data class AppTileModel(
    val item: CatalogItem,
    val artwork: Bitmap?,
    val isWideBanner: Boolean,
    val accentColor: Int,
)

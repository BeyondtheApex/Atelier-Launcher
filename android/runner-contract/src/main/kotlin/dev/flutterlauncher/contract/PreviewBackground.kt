package dev.flutterlauncher.contract

/** A desktop keeps its choice while a wallpaper project owns the background, even when hidden. */
enum class PreviewBackground {
    DEFAULT, SYSTEM, GRADIENT, PHOTO;

    fun active(wallpaperLoaded: Boolean) = if (wallpaperLoaded) DEFAULT else this

    companion object {
        const val KEY = "previewBackground"
        const val IMAGE = "previewPhoto"
        fun read(value: String?) = entries.firstOrNull { it.name == value } ?: DEFAULT
    }
}

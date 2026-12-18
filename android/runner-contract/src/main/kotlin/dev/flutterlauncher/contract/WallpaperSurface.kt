package dev.flutterlauncher.contract

/** Android's preview bit refers to the system wallpaper picker, not the debug window. */
data class WallpaperSurface(
    val attached: Boolean,
    val requested: Boolean,
    val width: Int,
    val height: Int,
    val density: Float,
    val displayId: Int,
    val picker: Boolean = false
) {
    val visible get() = requested && attached && width > 0 && height > 0

    fun state(): Map<String, Any> = mapOf(
        "visible" to visible, "preview" to picker,
        "width" to width, "height" to height, "density" to density, "displayId" to displayId
    )
}

enum class HiddenLayer {
    KEEP_RUNNING, BACKGROUND, DISCONNECT;

    fun running(shown: Boolean) = shown || this == KEEP_RUNNING
    fun linked(shown: Boolean) = shown || this != DISCONNECT
}

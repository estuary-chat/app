package chat.estuary.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import chat.estuary.platform.hasSystemColors
import chat.estuary.platform.systemColorsFromAccent
import chat.estuary.prefs.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/** Where the app's colors come from. */
enum class ColorSource {
    /** Estuary orange. */
    Estuary,

    /** The system's colors: Material You's from the wallpaper (Android), the accent color (the desktop). */
    Wallpaper,

    /** A color the user picked. */
    Custom,
}

enum class ThemeMode { System, Light, Dark }

enum class AvatarShape {
    Circle,
    Rounded,
    Square,
    ;

    val shape: Shape
        get() = when (this) {
            Circle -> CircleShape
            Rounded -> RoundedCornerShape(percent = 30)
            Square -> RoundedCornerShape(percent = 12)
        }
}

enum class ListDensity { Comfortable, Compact }

/** Where message times show: revealed by swiping the chat left, or always in each bubble. */
enum class MessageTimes { OnSwipe, InBubbles }

/** The color of the user's own bubbles. */
enum class BubbleColor { Accent, Subtle }

/** Everything the user can change about how Estuary looks. Per device. */
data class Appearance(
    // The desktop follows its accent colour unless the user chooses otherwise; Android starts orange.
    val source: ColorSource = if (systemColorsFromAccent && hasSystemColors) ColorSource.Wallpaper else ColorSource.Estuary,
    val customColor: Color = SeedPresets[4],
    val themeMode: ThemeMode = ThemeMode.System,
    /** Black backgrounds in dark mode (saves power on OLED screens). */
    val pureBlack: Boolean = false,
    val avatarShape: AvatarShape = AvatarShape.Circle,
    val networkBadges: Boolean = true,
    val density: ListDensity = ListDensity.Comfortable,
    /** Lines of the latest message under each chat: 0 to 2. */
    val previewLines: Int = 2,
    /** Text size relative to the default, 0.85 to 1.3. */
    val textScale: Float = 1f,
    /** The phone's font instead of Quicksand. */
    val systemFont: Boolean = false,
    /** Corner radius of message bubbles, in dp. */
    val bubbleRadius: Int = 18,
    val bubbleColor: BubbleColor = BubbleColor.Accent,
    val messageTimes: MessageTimes = MessageTimes.OnSwipe,
    /** Labels under the icons of the floating tab bar. */
    val tabLabels: Boolean = false,
    /**
     * The desktop: the tab rail down the left hides, and slides in over the chat list when the
     * pointer reaches the window's left edge.
     */
    val autoHideRail: Boolean = false,
) {
    /** The seed for generated schemes; `null` for wallpaper colors. */
    val seed: Color?
        get() = when (source) {
            ColorSource.Estuary -> EstuaryOrange
            ColorSource.Wallpaper -> null
            ColorSource.Custom -> customColor
        }
}

/** The current [Appearance], for composables that adapt to it (avatars, rows, bubbles). */
val LocalAppearance = staticCompositionLocalOf { Appearance() }

/**
 * The user's appearance choices, kept in [stored] (on Android the `appearance` shared
 * preferences, as before).
 */
class AppearanceStore(private val stored: KeyValueStore) {

    private val _state = MutableStateFlow(load(stored))
    val state: StateFlow<Appearance> = _state.asStateFlow()

    fun setSource(source: ColorSource) = update { it.copy(source = source) }

    /** Picks [color] and switches to it. */
    fun setCustomColor(color: Color) = update { it.copy(source = ColorSource.Custom, customColor = color) }

    fun update(change: (Appearance) -> Appearance) {
        save(stored, _state.updateAndGet(change))
    }

    fun reset() = update { Appearance() }

    private companion object {
        fun save(stored: KeyValueStore, value: Appearance) = stored.edit {
            putString("color_source", value.source.name)
            putInt("custom_color", value.customColor.toArgb())
            putString("theme_mode", value.themeMode.name)
            putBoolean("pure_black", value.pureBlack)
            putString("avatar_shape", value.avatarShape.name)
            putBoolean("network_badges", value.networkBadges)
            putString("density", value.density.name)
            putInt("preview_lines", value.previewLines)
            putFloat("text_scale", value.textScale)
            putBoolean("system_font", value.systemFont)
            putInt("bubble_radius", value.bubbleRadius)
            putString("bubble_color", value.bubbleColor.name)
            putString("message_times", value.messageTimes.name)
            putBoolean("tab_labels", value.tabLabels)
            putBoolean("auto_hide_rail", value.autoHideRail)
        }

        fun load(stored: KeyValueStore): Appearance {
            val d = Appearance()
            return Appearance(
                source = stored.enum("color_source", d.source),
                customColor = if (stored.contains("custom_color")) Color(stored.getInt("custom_color", 0)) else d.customColor,
                themeMode = stored.enum("theme_mode", d.themeMode),
                pureBlack = stored.getBoolean("pure_black", d.pureBlack),
                avatarShape = stored.enum("avatar_shape", d.avatarShape),
                networkBadges = stored.getBoolean("network_badges", d.networkBadges),
                density = stored.enum("density", d.density),
                previewLines = stored.getInt("preview_lines", d.previewLines).coerceIn(0, 2),
                textScale = stored.getFloat("text_scale", d.textScale).coerceIn(0.85f, 1.3f),
                systemFont = stored.getBoolean("system_font", d.systemFont),
                bubbleRadius = stored.getInt("bubble_radius", d.bubbleRadius).coerceIn(4, 28),
                bubbleColor = stored.enum("bubble_color", d.bubbleColor),
                messageTimes = stored.enum("message_times", d.messageTimes),
                tabLabels = stored.getBoolean("tab_labels", d.tabLabels),
                autoHideRail = stored.getBoolean("auto_hide_rail", d.autoHideRail),
            )
        }

        inline fun <reified E : Enum<E>> KeyValueStore.enum(key: String, default: E): E =
            getString(key)?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default
    }
}

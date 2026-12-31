package io.github.hyperantipeep.config

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import java.util.concurrent.atomic.AtomicBoolean

enum class ThemeMode(val wireValue: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色模式"),
    DARK("dark", "深色模式");

    companion object {
        fun fromWire(value: String?): ThemeMode {
            return entries.firstOrNull { it.wireValue == value } ?: SYSTEM
        }
    }
}

enum class AccentColorOption(
    val wireValue: String,
    val label: String,
    val seedColorArgb: Long?,
) {
    HYPER_BLUE("hyper_blue", "澎湃蓝", null),
    MONET_SYSTEM("monet_system", "莫奈取色", null),
    OCEAN_BLUE("ocean_blue", "深海蓝", 0xFF3482FFL),
    EMERALD("emerald", "翡翠绿", 0xFF36D167L),
    VIOLET("violet", "星云紫", 0xFF7C4DFFL),
    AMBER("amber", "琥珀橙", 0xFFFF7043L),
    ROSE("rose", "绯红粉", 0xFFE91E63L),
    TEAL("teal", "青碧蓝", 0xFF00BCD4L);

    val usesMonetEngine: Boolean
        get() = this != HYPER_BLUE

    companion object {
        fun fromWire(value: String?): AccentColorOption {
            return entries.firstOrNull { it.wireValue == value } ?: HYPER_BLUE
        }
    }
}

enum class BottomBarStyle(
    val wireValue: String,
    val label: String,
    val summary: String,
) {
    LIQUID_GLASS("liquid_glass", "液态玻璃", "流体折射悬浮胶囊底栏，支持滑块高亮拖拽"),
    FROSTED_GLASS("frosted_glass", "磨砂玻璃", "实时高斯模糊毛玻璃悬浮底栏与高光描边"),
    SOLID_FLOATING("solid_floating", "纯色悬浮", "关闭背景模糊，纯色圆角悬浮底栏，低渲染开销");

    companion object {
        fun fromWire(value: String?): BottomBarStyle {
            return entries.firstOrNull { it.wireValue == value } ?: LIQUID_GLASS
        }
    }
}

data class UiAppearanceSnapshot(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val pureBlackDark: Boolean = UiAppearancePrefs.DEFAULT_PURE_BLACK_DARK,
    val accentColor: AccentColorOption = AccentColorOption.HYPER_BLUE,
    val bottomBarStyle: BottomBarStyle = BottomBarStyle.LIQUID_GLASS,
    val enableTopBarBlur: Boolean = UiAppearancePrefs.DEFAULT_ENABLE_TOP_BAR_BLUR,
    val enableSquircle: Boolean = UiAppearancePrefs.DEFAULT_ENABLE_SQUIRCLE,
)

/**
 * Pure app-local UI appearance preferences (intentionally separate from libxposed RemotePreferences
 * so hooked system processes never deserialize or track UI theme flags).
 */
object UiAppearancePrefs {
    const val PREFS_NAME = "hyper_antipeep_ui_appearance"

    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_PURE_BLACK_DARK = "pure_black_dark"
    const val KEY_ACCENT_COLOR = "accent_color"
    const val KEY_BOTTOM_BAR_STYLE = "bottom_bar_style"
    const val KEY_ENABLE_TOP_BAR_BLUR = "enable_top_bar_blur"
    const val KEY_ENABLE_SQUIRCLE = "enable_squircle"

    const val DEFAULT_PURE_BLACK_DARK = true
    const val DEFAULT_ENABLE_TOP_BAR_BLUR = true
    const val DEFAULT_ENABLE_SQUIRCLE = true

    fun from(prefs: SharedPreferences?): UiAppearanceSnapshot {
        if (prefs == null) return UiAppearanceSnapshot()
        fun safeBool(key: String, default: Boolean): Boolean =
            runCatching { prefs.getBoolean(key, default) }.getOrDefault(default)

        fun safeString(key: String, default: String): String =
            runCatching { prefs.getString(key, default) ?: default }.getOrDefault(default)

        return UiAppearanceSnapshot(
            themeMode = ThemeMode.fromWire(safeString(KEY_THEME_MODE, ThemeMode.SYSTEM.wireValue)),
            pureBlackDark = safeBool(KEY_PURE_BLACK_DARK, DEFAULT_PURE_BLACK_DARK),
            accentColor = AccentColorOption.fromWire(
                safeString(KEY_ACCENT_COLOR, AccentColorOption.HYPER_BLUE.wireValue)
            ),
            bottomBarStyle = BottomBarStyle.fromWire(
                safeString(KEY_BOTTOM_BAR_STYLE, BottomBarStyle.LIQUID_GLASS.wireValue)
            ),
            enableTopBarBlur = safeBool(KEY_ENABLE_TOP_BAR_BLUR, DEFAULT_ENABLE_TOP_BAR_BLUR),
            enableSquircle = safeBool(KEY_ENABLE_SQUIRCLE, DEFAULT_ENABLE_SQUIRCLE),
        )
    }

    fun writeTo(editor: SharedPreferences.Editor, snapshot: UiAppearanceSnapshot): SharedPreferences.Editor {
        return editor
            .putString(KEY_THEME_MODE, snapshot.themeMode.wireValue)
            .putBoolean(KEY_PURE_BLACK_DARK, snapshot.pureBlackDark)
            .putString(KEY_ACCENT_COLOR, snapshot.accentColor.wireValue)
            .putString(KEY_BOTTOM_BAR_STYLE, snapshot.bottomBarStyle.wireValue)
            .putBoolean(KEY_ENABLE_TOP_BAR_BLUR, snapshot.enableTopBarBlur)
            .putBoolean(KEY_ENABLE_SQUIRCLE, snapshot.enableSquircle)
    }
}

object UiAppearanceManager {
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val _appearanceState = MutableStateFlow(UiAppearanceSnapshot())
    val appearanceState: StateFlow<UiAppearanceSnapshot> = _appearanceState.asStateFlow()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (initialized.compareAndSet(false, true)) {
            val prefs = app.getSharedPreferences(UiAppearancePrefs.PREFS_NAME, Context.MODE_PRIVATE)
            _appearanceState.value = UiAppearancePrefs.from(prefs)
        }
    }

    fun update(transform: (UiAppearanceSnapshot) -> UiAppearanceSnapshot): UiAppearanceSnapshot {
        val updated = _appearanceState.updateAndGet(transform)
        persist(updated)
        return updated
    }

    fun resetToDefaults(): UiAppearanceSnapshot {
        val defaults = UiAppearanceSnapshot()
        _appearanceState.value = defaults
        persist(defaults)
        return defaults
    }

    private fun persist(snapshot: UiAppearanceSnapshot) {
        val ctx = appContext ?: return
        val prefs = ctx.getSharedPreferences(UiAppearancePrefs.PREFS_NAME, Context.MODE_PRIVATE)
        UiAppearancePrefs.writeTo(prefs.edit(), snapshot).apply()
    }
}

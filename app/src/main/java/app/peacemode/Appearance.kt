package app.peacemode

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowInsetsController

internal enum class AppTextStyle(val label: String) {
    EDITORIAL_SERIF("Editorial Serif"),
    MODERN_SANS("Modern Sans"),
    TECHNICAL_MONO("Technical Mono"),
    SYSTEM_DEFAULT("System Default");

    val bodyTypeface: Typeface get() = when (this) {
        EDITORIAL_SERIF, MODERN_SANS -> Typeface.SANS_SERIF
        TECHNICAL_MONO -> Typeface.MONOSPACE
        SYSTEM_DEFAULT -> Typeface.DEFAULT
    }
    val mediumTypeface: Typeface by lazy { Typeface.create(bodyTypeface, 500, false) }
    val boldTypeface: Typeface by lazy { Typeface.create(bodyTypeface, Typeface.BOLD) }
    val headlineTypeface: Typeface by lazy {
        when (this) {
            EDITORIAL_SERIF -> Typeface.SERIF
            MODERN_SANS -> Typeface.create(Typeface.SANS_SERIF, 600, false)
            TECHNICAL_MONO -> mediumTypeface
            SYSTEM_DEFAULT -> Typeface.DEFAULT
        }
    }
}

internal data class AppearanceSettings(val dark: Boolean, val textStyle: AppTextStyle, val darkBackground: Int)

internal object Appearance {
    private const val FILE = "appearance"
    private const val DARK_MODE = "dark_mode"
    private const val TEXT_STYLE = "text_style"
    private const val DARK_BACKGROUND = "dark_bg_color"

    private fun preferences(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun settings(context: Context): AppearanceSettings {
        val preferences = preferences(context)
        val name = preferences.getString(TEXT_STYLE, null)
        return AppearanceSettings(
            dark = preferences.getBoolean(DARK_MODE, false),
            textStyle = AppTextStyle.entries.firstOrNull { it.name == name } ?: AppTextStyle.EDITORIAL_SERIF,
            darkBackground = readableDarkBackground(preferences.getInt(DARK_BACKGROUND, DEFAULT_DARK_BACKGROUND))
        )
    }

    fun setDark(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(DARK_MODE, enabled).apply()
    }

    fun setTextStyle(context: Context, style: AppTextStyle) {
        preferences(context).edit().putString(TEXT_STYLE, style.name).apply()
    }

    fun setDarkBackground(context: Context, color: Int) {
        preferences(context).edit().putInt(DARK_BACKGROUND, readableDarkBackground(color))
            .putBoolean(DARK_MODE, true).apply()
    }

    fun apply(activity: Activity) {
        val settings = settings(activity)
        if (settings.dark) activity.setTheme(R.style.Theme_PeaceMode_Dark)
        applyTextTheme(activity, settings.textStyle)
    }

    fun applyTextTheme(context: Context, style: AppTextStyle) {
        val overlay = when (style) {
            AppTextStyle.EDITORIAL_SERIF, AppTextStyle.MODERN_SANS -> R.style.PeaceModeSansText
            AppTextStyle.TECHNICAL_MONO -> R.style.PeaceModeMonoText
            AppTextStyle.SYSTEM_DEFAULT -> return
        }
        context.theme.applyStyle(overlay, true)
    }

    fun colors(context: Context, theme: AppearanceSettings = settings(context)): AppColors {
        if (theme.dark) return darkColors(context, theme.darkBackground)
        fun color(id: Int) = context.getColor(id)
        return AppColors(
            background = Color.WHITE, surface = color(R.color.peace_light_surface),
            raised = color(R.color.peace_light_raised), line = color(R.color.peace_light_line),
            text = color(R.color.peace_light_text), muted = color(R.color.peace_light_muted),
            mutedOnBackground = color(R.color.peace_light_muted), accent = Color.BLACK, onAccent = Color.WHITE,
            accentSurface = color(R.color.peace_light_accent_surface), ripple = color(R.color.peace_light_ripple),
            rippleOnAccent = color(R.color.peace_dark_ripple), inactiveTrack = color(R.color.peace_light_track),
            inactiveThumb = color(R.color.peace_light_thumb)
        )
    }

    fun darkColors(context: Context, background: Int) = AppColors(
        background = background,
        surface = ColorUtils.blendARGB(background, Color.WHITE, .06f),
        raised = ColorUtils.blendARGB(background, Color.BLACK, .12f),
        line = ColorUtils.blendARGB(background, Color.WHITE, .14f),
        text = DARK_PRIMARY_TEXT, muted = DARK_SECONDARY_TEXT, mutedOnBackground = DARK_SECONDARY_TEXT,
        accent = DARK_PRIMARY_TEXT, onAccent = Color.BLACK, accentSurface = darkAccentSurface(background),
        ripple = context.getColor(R.color.peace_dark_ripple), rippleOnAccent = context.getColor(R.color.peace_light_ripple),
        inactiveTrack = ColorUtils.blendARGB(background, Color.WHITE, .13f), inactiveThumb = DARK_SECONDARY_TEXT
    )

    @Suppress("DEPRECATION")
    fun styleSystemBars(window: Window, dark: Boolean, background: Int) {
        window.setBackgroundDrawable(ColorDrawable(background))
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = background
            window.navigationBarColor = background
        } else {
            window.navigationBarColor = Color.TRANSPARENT
        }
        window.navigationBarDividerColor = Color.TRANSPARENT
        // Edge-to-edge activities already paint the same background behind their inset padding.
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) {
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            // PhoneWindow.getInsetsController() can dereference an uncreated
            // DecorView during onCreate on Realme UI. Obtain the view first
            // and apply icon contrast only once it has a window token.
            val decor = window.decorView
            fun applyContrast(view: View) {
                view.windowInsetsController?.setSystemBarsAppearance(if (dark) 0 else lightBars, lightBars)
            }
            if (decor.isAttachedToWindow) applyContrast(decor)
            else decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.removeOnAttachStateChangeListener(this)
                    applyContrast(view)
                }
                override fun onViewDetachedFromWindow(view: View) = Unit
            })
        }
    }
}

internal data class AppColors(
    val background: Int, val surface: Int, val raised: Int, val line: Int,
    val text: Int, val muted: Int, val mutedOnBackground: Int,
    val accent: Int, val onAccent: Int, val accentSurface: Int,
    val ripple: Int, val rippleOnAccent: Int, val inactiveTrack: Int, val inactiveThumb: Int
)

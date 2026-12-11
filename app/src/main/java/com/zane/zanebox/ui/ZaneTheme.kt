package com.zane.zanebox.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zane.zanebox.data.AppData

/** AnyBox 2.1.9 palette values collapsed into the Compose surface model. */
@Immutable
data class ZaneSkinPalette(
    val name: String,
    val primary: Color,
    val primaryDark: Color,
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val onSurface: Color,
    val secondaryText: Color,
    val divider: Color,
    val iconTile: Color,
    val selectedSurface: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val backdropStart: Color,
    val backdropCenter: Color,
    val backdropEnd: Color,
    val onPrimary: Color = Color.White,
    val dark: Boolean = false,
    val hairlineStrong: Color = divider,
    val textTertiary: Color = secondaryText,
    val chipSelectedBg: Color = iconTile,
    val monoNumbers: Boolean = false,
    val switchTrackOff: Color = Color(0xFFD5D8DF),
)

private val PrismLight = ZaneSkinPalette(
    name = "prism",
    primary = Color(0xFF176D95), primaryDark = Color(0xFF176D95),
    background = Color(0xFFEAEBF3), surface = Color(0x66FFFFFF), surfaceElevated = Color(0xFFF7F8FA),
    onSurface = Color(0xFF1D2733), secondaryText = Color(0xFF525E6C), divider = Color(0xFFE8EAED),
    iconTile = Color(0xFFE5F4FB), selectedSurface = Color(0x14229ED9), success = Color(0xFF248A3D),
    warning = Color(0xFFF28A00), error = Color(0xFFD70015),
    backdropStart = Color(0xFFEEF2FF), backdropCenter = Color(0xFFE9EDFC), backdropEnd = Color(0xFFE4EAFB),
    hairlineStrong = Color(0xFFD5DAE2), textTertiary = Color(0xFF7A8694),
)

private val LinearLight = ZaneSkinPalette(
    name = "linear",
    primary = Color(0xFF5E6AD2), primaryDark = Color(0xFF828FFF),
    background = Color(0xFF010102), surface = Color(0xFF0F1011), surfaceElevated = Color(0xFF18191A),
    onSurface = Color(0xFFF7F8F8), secondaryText = Color(0xFF8A8F98), divider = Color(0xFF23252A),
    iconTile = Color(0xFF1B1E36), selectedSurface = Color(0xFF151828), success = Color(0xFF27A644),
    warning = Color(0xFFF5A623), error = Color(0xFFE5484D),
    backdropStart = Color(0xFF010102), backdropCenter = Color(0xFF08090A), backdropEnd = Color(0xFF010102),
    onPrimary = Color.White, dark = true,
    hairlineStrong = Color(0xFF343841), textTertiary = Color(0xFF62666D),
    chipSelectedBg = Color(0xFF1B1E36), monoNumbers = true,
    switchTrackOff = Color(0xFF2A2D35),
)

private val ClaudeLight = LinearLight.copy(
    name="claude", primary=Color(0xFFCC785C), primaryDark=Color(0xFFA9583E),
    background=Color(0xFFFAF9F5), surface=Color(0xFFF5F2EA), surfaceElevated=Color(0xFFEDE7DC),
    onSurface=Color(0xFF252523), secondaryText=Color(0xFF6C6A64), divider=Color(0xFFE5DEC9),
    iconTile=Color(0xFFEFE6D8), selectedSurface=Color(0xFFEFE6D8),
    success=Color(0xFF286C45), warning=Color(0xFF865C09), error=Color(0xFFAA3434),
    backdropStart=Color(0xFFFAF9F5), backdropCenter=Color(0xFFFAF9F5), backdropEnd=Color(0xFFFAF9F5),
    onPrimary=Color.White, dark=false,
    hairlineStrong=Color(0xFFD6CCBE), textTertiary=Color(0xFF8C887F),
    chipSelectedBg=Color(0xFFEFE6D8), monoNumbers=false,
    switchTrackOff=Color(0xFFDCD3C2),
)
private val SupabaseDark = LinearLight.copy(
    name="supabase", primary=Color(0xFF3ECF8E), primaryDark=Color(0xFF24B47E),
    background=Color(0xFF1C1C1C), surface=Color(0xFF252525), surfaceElevated=Color(0xFF303030),
    onSurface=Color(0xFFF5F5F5), secondaryText=Color(0xFFB2B2B2), divider=Color(0xFF383838),
    iconTile=Color(0xFF193D2C), selectedSurface=Color(0xFF193D2C),
    success=Color(0xFF3ECF8E), warning=Color(0xFFF4C76C), error=Color(0xFFFF9696),
    backdropStart=Color(0xFF1C1C1C), backdropCenter=Color(0xFF1C1C1C), backdropEnd=Color(0xFF1C1C1C),
    onPrimary=Color(0xFF171717), dark=true,
    hairlineStrong=Color(0xFF4A4A4A), textTertiary=Color(0xFF7E7E7E),
    chipSelectedBg=Color(0xFF193D2C), monoNumbers=true,
    switchTrackOff=Color(0xFF3A3A3A),
)
private val MiroLight = LinearLight.copy(
    name="miro", primary=Color(0xFF1C1C1E), primaryDark=Color(0xFF1C1C1E),
    background=Color.White, surface=Color(0xFFF7F8FA), surfaceElevated=Color(0xFFEFF1F5),
    onSurface=Color(0xFF1C1C1E), secondaryText=Color(0xFF555A6A), divider=Color(0xFFE0E2E8),
    iconTile=Color(0xFFFFD02F), selectedSurface=Color(0xFFFFF4C4),
    success=Color(0xFF187574), warning=Color(0xFF746019), error=Color(0xFF9C2929),
    backdropStart=Color.White, backdropCenter=Color.White, backdropEnd=Color.White,
    onPrimary=Color.White, dark=false,
    hairlineStrong=Color(0xFFCDD1DC), textTertiary=Color(0xFF7C8294),
    chipSelectedBg=Color(0xFFFFD02F), monoNumbers=false,
    switchTrackOff=Color(0xFFD6D9E2),
)
internal val SootDark = LinearLight.copy(
    name="soot", primary=Color(0xFFEFEDE9), primaryDark=Color(0xFFDCD8D0),
    background=Color(0xFF13110F), surface=Color(0xFF1E1C19), surfaceElevated=Color(0xFF272420),
    onSurface=Color(0xFFEFEDE9), secondaryText=Color(0xFFA8A49E), divider=Color(0xFF38342E),
    iconTile=Color(0xFF2F2B26), selectedSurface=Color(0xFF25221E),
    success=Color(0xFF47B881), warning=Color(0xFFEAB308), error=Color(0xFFF06A6A),
    backdropStart=Color(0xFF13110F), backdropCenter=Color(0xFF13110F), backdropEnd=Color(0xFF13110F),
    onPrimary=Color(0xFF13110F), dark=true,
    hairlineStrong=Color(0xFF4E4942), textTertiary=Color(0xFF7C7770),
    chipSelectedBg=Color(0xFF2F2B26), monoNumbers=true,
    switchTrackOff=Color(0xFF38342E),
)
internal val RaycastDark = LinearLight.copy(
    name="raycast", primary=Color(0xFFFFFFFF), primaryDark=Color(0xFFE8E8E8),
    background=Color(0xFF07080A), surface=Color(0xFF0D0D0D), surfaceElevated=Color(0xFF121212),
    onSurface=Color(0xFFF4F4F6), secondaryText=Color(0xFF9C9C9D), divider=Color(0xFF242728),
    iconTile=Color(0xFF261618), selectedSurface=Color(0xFF1B1518),
    success=Color(0xFF59D499), warning=Color(0xFFFFC533), error=Color(0xFFFF6161),
    backdropStart=Color(0xFF07080A), backdropCenter=Color(0xFF07080A), backdropEnd=Color(0xFF07080A),
    onPrimary=Color(0xFF000000), dark=true,
    hairlineStrong=Color(0xFF434345), textTertiary=Color(0xFF7D7F82),
    chipSelectedBg=Color(0xFF261618), monoNumbers=true,
    switchTrackOff=Color(0xFF242728),
)
internal val VercelLight = LinearLight.copy(
    name="vercel", primary=Color(0xFF171717), primaryDark=Color(0xFF0070F3),
    background=Color(0xFFFAFAFA), surface=Color(0xFFFFFFFF), surfaceElevated=Color(0xFFF5F5F5),
    onSurface=Color(0xFF171717), secondaryText=Color(0xFF4D4D4D), divider=Color(0xFFEBEBEB),
    iconTile=Color(0xFFD3E5FF), selectedSurface=Color(0xFFEFF6FF),
    success=Color(0xFF0070F3), warning=Color(0xFFAB570A), error=Color(0xFFC50000),
    backdropStart=Color(0xFFFAFAFA), backdropCenter=Color(0xFFFAFAFA), backdropEnd=Color(0xFFFAFAFA),
    onPrimary=Color(0xFFFFFFFF), dark=false,
    hairlineStrong=Color(0xFFA1A1A1), textTertiary=Color(0xFF6B6B6B),
    chipSelectedBg=Color(0xFFD3E5FF), monoNumbers=true,
    switchTrackOff=Color(0xFFD4D4D4),
)
internal val AppleLight = LinearLight.copy(
    name="apple", primary=Color(0xFF0066CC), primaryDark=Color(0xFF0071E3),
    background=Color(0xFFF5F5F7), surface=Color(0xFFFFFFFF), surfaceElevated=Color(0xFFFAFAFC),
    onSurface=Color(0xFF1D1D1F), secondaryText=Color(0xFF5C5C60), divider=Color(0xFFE0E0E0),
    iconTile=Color(0xFFD6EAFF), selectedSurface=Color(0xFFE8F2FF),
    success=Color(0xFF248A3D), warning=Color(0xFFB25000), error=Color(0xFFD70015),
    backdropStart=Color(0xFFF5F5F7), backdropCenter=Color(0xFFF5F5F7), backdropEnd=Color(0xFFF5F5F7),
    onPrimary=Color(0xFFFFFFFF), dark=false,
    hairlineStrong=Color(0xFFD2D2D7), textTertiary=Color(0xFF68686E),
    chipSelectedBg=Color(0xFFD6EAFF), monoNumbers=false,
    switchTrackOff=Color(0xFFD2D2D7),
)

internal val allSkinPalettes = listOf(
    PrismLight, LinearLight, ClaudeLight, SupabaseDark, MiroLight, SootDark, RaycastDark, VercelLight, AppleLight
)

val LocalZaneSkin = compositionLocalOf { PrismLight }

val skinPalette: ZaneSkinPalette
    @Composable get() = LocalZaneSkin.current
val skinPrimary: Color
    @Composable get() = LocalZaneSkin.current.primary
val skinPrimaryDark: Color
    @Composable get() = LocalZaneSkin.current.primaryDark
val skinBackground: Color
    @Composable get() = MaterialTheme.colorScheme.background
val skinSurface: Color
    @Composable get() = MaterialTheme.colorScheme.surface
val skinSurfaceElevated: Color
    @Composable get() = LocalZaneSkin.current.surfaceElevated
val skinOnSurface: Color
    @Composable get() = MaterialTheme.colorScheme.onSurface
val skinSecondaryText: Color
    @Composable get() = LocalZaneSkin.current.secondaryText
val skinDivider: Color
    @Composable get() = LocalZaneSkin.current.divider
val skinIconTile: Color
    @Composable get() = LocalZaneSkin.current.iconTile
val skinSelectedSurface: Color
    @Composable get() = LocalZaneSkin.current.selectedSurface
val skinSuccess: Color
    @Composable get() = LocalZaneSkin.current.success
val skinWarning: Color
    @Composable get() = LocalZaneSkin.current.warning
val skinError: Color
    @Composable get() = MaterialTheme.colorScheme.error

private val ZaneShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
    small = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
)

private val ZaneTypography = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontFamily = FontFamily.SansSerif),
        displayMedium = displayMedium.copy(fontFamily = FontFamily.SansSerif),
        displaySmall = displaySmall.copy(fontFamily = FontFamily.SansSerif),
        headlineLarge = headlineLarge.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold),
        headlineMedium = headlineMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold),
        headlineSmall = headlineSmall.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold),
        titleLarge = titleLarge.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
        titleMedium = titleMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
        titleSmall = titleSmall.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
        bodyLarge = bodyLarge.copy(fontFamily = FontFamily.SansSerif),
        bodyMedium = bodyMedium.copy(fontFamily = FontFamily.SansSerif),
        bodySmall = bodySmall.copy(fontFamily = FontFamily.SansSerif),
        labelLarge = labelLarge.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
        labelMedium = labelMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
        labelSmall = labelSmall.copy(fontFamily = FontFamily.SansSerif),
    )
}

@Composable
fun ZaneTheme(data: AppData, content: @Composable () -> Unit) {
    val view=LocalView.current
    val context=LocalContext.current
    val skin=when(resolvedUiSkin(data.setting("uiSkin"))) {
        "linear"->LinearLight; "claude"->ClaudeLight; "supabase"->SupabaseDark; "miro"->MiroLight; "soot"->SootDark
        "raycast"->RaycastDark; "vercel"->VercelLight; "apple"->AppleLight; else->PrismLight
    }
    SideEffect { (context as? android.app.Activity)?.window?.let{configureSystemBars(it,view,skin.dark)} }
    val inverseBg = if(skin.dark) skin.surfaceElevated else Color(0xFF1F2228)
    val inverseFg = if(skin.dark) skin.onSurface else Color(0xFFF7F8F8)
    val colors = (if(skin.dark)darkColorScheme() else lightColorScheme()).copy(
        primary = skin.primary, onPrimary = skin.onPrimary, primaryContainer = skin.iconTile,
        onPrimaryContainer = skin.onSurface, secondary = skin.secondaryText, onSecondary = if(skin.dark)skin.background else Color.White,
        background = skin.background, onBackground = skin.onSurface, surface = skin.surface,
        onSurface = skin.onSurface, surfaceVariant = skin.surfaceElevated, onSurfaceVariant = skin.secondaryText,
        error = skin.error, onError = if(skin.dark)skin.background else Color.White, outline = skin.divider, outlineVariant = skin.divider,
        surfaceContainer = skin.surfaceElevated,
        inverseSurface = inverseBg, inverseOnSurface = inverseFg, inversePrimary = skin.primaryDark,
    ).let { colors ->
        if(skin.name!="prism")colors.copy(
            secondaryContainer=skin.surfaceElevated,onSecondaryContainer=skin.onSurface,
            tertiary=skin.primary,onTertiary=skin.onPrimary,tertiaryContainer=skin.iconTile,onTertiaryContainer=skin.onSurface,
            surfaceContainerLowest=skin.background,surfaceContainerLow=skin.surface,
            surfaceContainerHigh=skin.surfaceElevated,surfaceContainerHighest=skin.surfaceElevated,
        ) else colors
    }
    CompositionLocalProvider(
        LocalZaneSkin provides skin,
    ) {
        val typography=if(skin.name=="claude" || skin.name=="soot")ZaneTypography.copy(
            headlineLarge=ZaneTypography.headlineLarge.copy(fontFamily=FontFamily.Serif),
            headlineMedium=ZaneTypography.headlineMedium.copy(fontFamily=FontFamily.Serif),
            headlineSmall=ZaneTypography.headlineSmall.copy(fontFamily=FontFamily.Serif),
            titleLarge=ZaneTypography.titleLarge.copy(fontFamily=FontFamily.Serif),
        ) else ZaneTypography
        val shapes=when(skin.name) {
            "linear"->ZaneShapes.copy(
                extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
                small=androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                medium=androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                large=androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                extraLarge=androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            )
            "soot"->ZaneShapes.copy(
                extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
                small=androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                medium=androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                large=androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                extraLarge=androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            )
            "raycast"->ZaneShapes.copy(
                extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
                small=androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                medium=androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                large=androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                extraLarge=androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            )
            "vercel"->ZaneShapes.copy(
                extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
                small=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
                medium=androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                large=androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                extraLarge=androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
            )
            "apple"->ZaneShapes.copy(
                extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                small=androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                medium=androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                large=androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                extraLarge=androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
            )
            "miro"->ZaneShapes.copy(extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(50),small=androidx.compose.foundation.shape.RoundedCornerShape(24.dp),medium=androidx.compose.foundation.shape.RoundedCornerShape(24.dp),large=androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
            "supabase"->ZaneShapes.copy(extraSmall=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),small=androidx.compose.foundation.shape.RoundedCornerShape(6.dp),medium=androidx.compose.foundation.shape.RoundedCornerShape(12.dp),large=androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            else->ZaneShapes.copy(large=androidx.compose.foundation.shape.RoundedCornerShape(if(skin.name=="prism")14.dp else 12.dp))
        }
        MaterialTheme(colorScheme = colors, typography = typography, shapes = shapes){
            UiLanguageProvider(data, content)
        }
    }
}

/** Uses the original vector backgrounds instead of approximating their gradients. */
@Composable
fun UiBackdrop(modifier: Modifier = Modifier, home:Boolean=true) {
    val context=androidx.compose.ui.platform.LocalContext.current
    val skin=LocalZaneSkin.current
    if(skin.name!="prism") { Canvas(modifier.fillMaxSize()){drawRect(skin.background)}; return }
    val name=if(home) "anybox_home_background" else "skin_prism_window"
    val drawable=androidx.compose.runtime.remember(name,context) {
        val id=context.resources.getIdentifier("zb_ref_${name}","drawable",context.packageName)
        androidx.core.content.ContextCompat.getDrawable(context,id)!!.mutate()
    }
    Canvas(modifier.fillMaxSize()) {
        drawIntoCanvas {canvas->
            drawable.setBounds(0,0,size.width.toInt(),size.height.toInt())
            drawable.draw(canvas.nativeCanvas)
        }
    }
}

/** The final AnyBox node scene uses a fixed light backdrop, including in night mode. */
@Composable internal fun NativeHomeAppearance(home:Boolean,content:@Composable ()->Unit) {
    if(!home){content();return}
    val view=LocalView.current;val context=LocalContext.current
    SideEffect{(context as? android.app.Activity)?.window?.let{configureSystemBars(it,view,false)}}
    MaterialTheme(colorScheme=MaterialTheme.colorScheme.copy(background=Color(0xFFE9EDFC),surface=Color.White.copy(alpha=.8f),surfaceVariant=Color.White.copy(alpha=.8f),onSurface=Color(0xFF182230),onBackground=Color(0xFF182230),onSurfaceVariant=Color(0xFF5D697A),primary=Color(0xFF0066CC),primaryContainer=Color(0xFFD3E2FF),onPrimaryContainer=Color(0xFF0066CC),outlineVariant=Color(0xFFCBD5E1)),content=content)
}

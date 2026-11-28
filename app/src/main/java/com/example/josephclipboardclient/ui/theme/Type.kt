@file:OptIn(ExperimentalTextApi::class)

package com.EntropicSoftwareLab.ClipboardShare.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import com.EntropicSoftwareLab.ClipboardShare.R

/*
 * Type system, mirrored on the Windows client (theme/Type.kt):
 *  - Voice: text slots use EB Garamond (OFL-1.1), bundled as a variable font in res/font.
 *    Windows still uses the platform serif.
 *  - Numerals: pure numeric/data text merges [TabularFigures] (IBM Plex, tnum) so live values
 *    don't reflow as digits change width; digits that sit inside sentences keep the platform serif
 *    (FontFamily.Serif) via the digit helper below.
 * Geist and Inter were dropped when the ramp moved to serif; neither ships any more.
 */
val Garamond = FontFamily(
    Font(R.font.eb_garamond_variable, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.eb_garamond_variable, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(R.font.eb_garamond_variable, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
    Font(R.font.eb_garamond_variable, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
)

val PlexSans = FontFamily(
    Font(R.font.ibm_plex_sans_variable, FontWeight.Normal),
    Font(R.font.ibm_plex_sans_variable, FontWeight.Medium),
    Font(R.font.ibm_plex_sans_variable, FontWeight.SemiBold),
    Font(R.font.ibm_plex_sans_variable, FontWeight.Bold),
)

/**
 * Type scale mirroring res/values/styles.xml (TextAppearance.App.*): Bold headings/titles, Medium
 * labels, Normal body. Starts from the M3 default scale (so every slot a screen might touch is covered),
 * puts the serif voice on every slot — content and controls alike — then overrides the five app
 * styles with their sizes/weights.
 */
private val Base = Typography()
val AppTypography = Base.copy(
    displayLarge = Base.displayLarge.copy(fontFamily = Garamond),
    displayMedium = Base.displayMedium.copy(fontFamily = Garamond),
    displaySmall = Base.displaySmall.copy(fontFamily = Garamond),
    headlineLarge = Base.headlineLarge.copy(fontFamily = Garamond),
    headlineMedium = Base.headlineMedium.copy(fontFamily = Garamond),
    headlineSmall = TextStyle(fontFamily = Garamond, fontWeight = FontWeight.Medium, fontSize = 24.sp), // App.Headline
    titleLarge = Base.titleLarge.copy(fontFamily = Garamond),
    titleMedium = TextStyle(fontFamily = Garamond, fontWeight = FontWeight.Medium, fontSize = 18.sp),   // App.Title
    titleSmall = Base.titleSmall.copy(fontFamily = Garamond),
    bodyLarge = TextStyle(fontFamily = Garamond, fontWeight = FontWeight.Normal, fontSize = 15.sp),   // App.Body
    bodyMedium = Base.bodyMedium.copy(fontFamily = Garamond),
    bodySmall = TextStyle(fontFamily = Garamond, fontWeight = FontWeight.Normal, fontSize = 12.sp),   // App.Caption
    labelLarge = TextStyle(fontFamily = Garamond, fontWeight = FontWeight.Medium, fontSize = 14.sp),     // App.Label
    labelMedium = Base.labelMedium.copy(fontFamily = Garamond),
    labelSmall = Base.labelSmall.copy(fontFamily = Garamond),
)

/**
 * Tabular (monospaced) figures — apply to live numeric/data text (transfer %, MB, MB/s, ETA, timers,
 * the tutorial "i / N" counter) so values don't reflow as digits change width. Plex base to match the
 * content text these numbers sit in. Merge onto any base style: `style.merge(TabularFigures)`.
 */
val TabularFigures = TextStyle(fontFamily = PlexSans, fontFeatureSettings = "tnum")

/**
 * Keeps digits in the font they had before EB Garamond (the platform serif), so only the words
 * change voice. Wrap any text that can contain numbers: Text(withOriginalDigits(s), ...).
 */
fun withOriginalDigits(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        val start = i
        val isDigit = Character.isDigit(text[i])
        while (i < text.length && Character.isDigit(text[i]) == isDigit) i++
        if (isDigit) withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append(text, start, i) }
        else append(text, start, i)
    }
}

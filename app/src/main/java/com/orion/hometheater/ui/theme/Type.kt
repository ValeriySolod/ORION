package com.orion.hometheater.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.orion.hometheater.R

object OrionTypography {
    private val inter = FontFamily(
        Font(R.font.orion_inter_regular, FontWeight.Normal),
        Font(R.font.orion_inter_medium, FontWeight.Medium),
        Font(R.font.orion_inter_semibold, FontWeight.SemiBold),
        Font(R.font.orion_inter_bold, FontWeight.Bold),
    )

    private fun style(weight: Int, size: Float, height: Float, spacing: Float = 0f) = TextStyle(
        fontFamily = inter,
        fontWeight = FontWeight(weight),
        fontSize = size.sp,
        lineHeight = height.sp,
        letterSpacing = spacing.em,
    )

    val key = style(600, 16f, 20f)
    val wideKey = style(600, 12.5f, 16f)
    val button = style(600, 14f, 19f)
    val player = style(600, 13.5f, 18f)
    val filter = style(600, 13f, 18f)
    val screen = style(700, 28f, 32f, -.02f)
    val trackTitle = style(700, 29f, 32f, -.02f)
    val panel = style(700, 19f, 24f)
    val message = style(700, 26f, 30f, -.02f)
    val subpanel = style(700, 16f, 20f)
    val appLarge = style(700, 36f, 44f, -.02f)
    val app = style(700, 24f, 29f, -.02f)
    val clock = style(500, 15f, 19f)
    val logo = style(600, 15f, 19f, .2f)
    val menu = style(600, 14.5f, 19f)
    val tileLabel = style(600, 12f, 16f)
    val tileTitle = style(700, 18f, 20f)
    val smallTileTitle = style(700, 15f, 19f)
    val tileSubtitle = style(500, 12.5f, 17f)
    val tileSubtitleStrong = style(600, 12.5f, 17f)
    val tileYear = style(500, 12f, 16f)
    val rowValue = style(400, 14f, 20f)
    val rowTitle = style(600, 14f, 20f)
    val track = style(500, 14f, 20f)
    val currentTrack = style(700, 14f, 20f)
    val details = style(400, 13f, 19f)
    val detailsStrong = style(600, 13f, 19f)
    val description = style(400, 13.5f, 19.5f)
    val search = style(600, 23f, 28f)
    val playerTime = player.copy(fontFeatureSettings = "tnum")
}


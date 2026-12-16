package co.electriccoin.zcash.ui.screen.ai

import androidx.annotation.DrawableRes
import co.electriccoin.zcash.ui.R

/**
 * ZC-2120 (owner W-174): the official "Built in Venice" badge (venice.ai/brand). Apps powered by Venice may show it;
 * the dark badge goes on a light background and the light badge on a dark one. The drawables are exact copies of
 * Venice's SVG files: never redraw, recolour or stretch them. A tap opens [URL] in the browser; nothing is sent.
 */
object VeniceBadge {
    const val URL = "https://venice.ai"

    /** [luminance] of the background the badge sits on (Compose `Color.luminance()`, 0 = black, 1 = white). */
    @DrawableRes
    fun badgeForBackgroundLuminance(luminance: Float): Int =
        if (luminance < DARK_BELOW) R.drawable.built_in_venice_light else R.drawable.built_in_venice_dark

    private const val DARK_BELOW = 0.5f
}

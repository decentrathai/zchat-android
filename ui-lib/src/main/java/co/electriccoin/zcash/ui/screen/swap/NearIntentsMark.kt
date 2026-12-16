package co.electriccoin.zcash.ui.screen.swap

import androidx.annotation.DrawableRes
import co.electriccoin.zcash.ui.R

/**
 * ZC-2120 (owner W-174 addendum): the official NEAR Intents logo (NEAR Foundation Brand Hub,
 * NEAR_Intents_Logos_public.zip), shown on the Swap screen only to identify Intents Technology as the technology
 * provider (1ClickSwap API Terms 3.5): no partnership or endorsement wording, no link, never implying that ZChat runs
 * the 1Click service (4.7(a)). The drawables are exact copies of the Primary_Black (light backgrounds) and
 * Primary_White (dark backgrounds) SVG files.
 */
object NearIntentsMark {
    /** [luminance] of the background the logo sits on (Compose `Color.luminance()`, 0 = black, 1 = white). */
    @DrawableRes
    fun logoForBackgroundLuminance(luminance: Float): Int =
        if (luminance < DARK_BELOW) R.drawable.near_intents_logo_on_dark else R.drawable.near_intents_logo_on_light

    private const val DARK_BELOW = 0.5f
}

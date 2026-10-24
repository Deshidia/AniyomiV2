package eu.kanade.tachiyomi.ui.player.controls.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.player.PlayerViewModel
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

// mpv expresses sub-font-size / sub-border-size in "scaled pixels" relative to a 720px tall video
private const val MPV_REFERENCE_HEIGHT = 720f

// mpv's default vertical margin for subtitles (sub-margin-y), in the same scaled pixels
private const val MPV_SUBTITLE_MARGIN = 22f

/**
 * Draws the line translated by [PlayerViewModel] on top of the video, trying to look like mpv's own
 * subtitles by reusing the font size, scale, colors, border and position the user configured.
 *
 * When "show original subtitles too" is enabled, mpv keeps drawing the original line at the bottom and
 * this overlay is moved up so both are readable.
 */
@Composable
fun TranslatedSubtitle(
    viewModel: PlayerViewModel,
    modifier: Modifier = Modifier,
) {
    val preferences = remember { Injekt.get<SubtitlePreferences>() }

    val enabled by preferences.translateSubtitles().collectAsState()
    val showOriginal by preferences.translationShowOriginal().collectAsState()
    val fontSize by preferences.subtitleFontSize().collectAsState()
    val fontScale by preferences.subtitleFontScale().collectAsState()
    val borderSize by preferences.subtitleBorderSize().collectAsState()
    val bold by preferences.boldSubtitles().collectAsState()
    val italic by preferences.italicSubtitles().collectAsState()
    val textColor by preferences.textColorSubtitles().collectAsState()
    val borderColor by preferences.borderColorSubtitles().collectAsState()
    val backgroundColor by preferences.backgroundColorSubtitles().collectAsState()
    val position by preferences.subtitlePos().collectAsState()
    val text by viewModel.translatedSubtitle.collectAsState()

    if (!enabled || text.isEmpty()) return

    val density = LocalDensity.current

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val unit = constraints.maxHeight / MPV_REFERENCE_HEIGHT
        val fontPx = fontSize * fontScale * unit
        val borderPx = borderSize * unit

        // sub-pos: 100 = bottom of the video, lower values move the subtitles up
        val positionOffsetPx = (100 - position).coerceAtLeast(0) / 100f * constraints.maxHeight
        // Room for (up to) two lines of the original subtitle that mpv keeps drawing
        val originalOffsetPx = if (showOriginal) fontPx * 2.6f else 0f
        val bottomPx = positionOffsetPx + MPV_SUBTITLE_MARGIN * unit + originalOffsetPx

        val style = TextStyle(
            fontSize = with(density) { fontPx.toSp() },
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
            textAlign = TextAlign.Center,
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = with(density) { bottomPx.toDp() }, start = 24.dp, end = 24.dp)
                .background(Color(backgroundColor)),
        ) {
            if (borderPx > 0f) {
                Text(
                    text = text,
                    style = style.copy(
                        color = Color(borderColor),
                        drawStyle = Stroke(width = borderPx * 2, join = StrokeJoin.Round),
                    ),
                )
            }
            Text(
                text = text,
                style = style.copy(color = Color(textColor)),
            )
        }
    }
}

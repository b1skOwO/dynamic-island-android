package jp.co.kosku.dynamicisland.ui.lyrics

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.co.kosku.dynamicisland.lyrics.model.LyricsUiState
import jp.co.kosku.dynamicisland.lyrics.model.SyncedLine
import jp.co.kosku.dynamicisland.lyrics.model.WordSegment
import kotlin.math.roundToInt

private const val WORD_LEAD_MS = 140L
private const val WORD_RAMP_MS = 220f
private const val WORD_STAGGER_MS = 35L
private const val DIM_ALPHA = 0.34f

private val DimLineColor = Color(0xFF7C8291)
private val InterludeColor = Color(0xFF8AB4FF)

/**
 * Expanded lyrics block: previous / current / next line. The current line
 * cross-fades on line change; words light up with a short stagger when word
 * timing exists; lines wider than the island scroll to completion over the
 * line's progress (so the scroll finishes as `remainingMs` reaches zero).
 */
@Composable
fun LyricsView(
    active: LyricsUiState.Active,
    positionMs: Long,
    wordSyncEnabled: Boolean,
    maxVisibleLines: Int,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 14.sp,
    textAlign: TextAlign = TextAlign.Start,
    interludeSymbol: String = "♪"
) {
    val visible = maxVisibleLines.coerceIn(1, 5)
    val currentLine = active.currentLine?.takeIf { !active.isInterlude && it.text.isNotBlank() }
    val previousText = if (visible >= 3) active.previousLine?.text?.takeIf { it.isNotBlank() }.orEmpty() else ""
    val nextText = if (visible >= 2) active.nextLine?.text?.takeIf { it.isNotBlank() }.orEmpty() else ""
    val lineProgress = lineProgressAt(active, positionMs)

    val dimStyle = remember(fontSize) {
        TextStyle(
            color = DimLineColor,
            fontSize = (fontSize.value * 0.84f).sp,
            fontWeight = FontWeight.Normal
        )
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (visible >= 3) {
            DimLyricLine(
                text = previousText,
                style = dimStyle,
                modifier = Modifier.fillMaxWidth()
            )
        }

        CurrentLineCrossfade(
            line = currentLine,
            positionMs = positionMs,
            progress = lineProgress,
            wordSyncEnabled = wordSyncEnabled,
            fontSize = fontSize,
            textAlign = textAlign,
            interludeSymbol = interludeSymbol,
            modifier = Modifier.fillMaxWidth()
        )

        if (visible >= 2) {
            DimLyricLine(
                text = nextText,
                style = dimStyle,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private fun lineProgressAt(active: LyricsUiState.Active, positionMs: Long): Float {
    val line = active.currentLine ?: return 0f
    if (active.isInterlude) return 0f
    val duration = (line.endMs - line.startMs).coerceAtLeast(1L)
    return ((positionMs - line.startMs).toFloat() / duration).coerceIn(0f, 1f)
}

/**
 * Single-line compact lyric for the collapsed island. Falls back to "♪" before
 * the first line and during interludes.
 */
@Composable
fun CollapsedLyricLine(
    active: LyricsUiState.Active,
    positionMs: Long,
    wordSyncEnabled: Boolean,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 12.sp,
    interludeSymbol: String = "♪"
) {
    val line = active.currentLine?.takeIf { !active.isInterlude && it.text.isNotBlank() }
    val lineProgress = lineProgressAt(active, positionMs)
    val target = remember(line) { LyricTarget.of(line) }
    AnimatedContent(
        targetState = target,
        contentKey = { it.key },
        transitionSpec = {
            fadeIn(animationSpec = tween(220)) togetherWith fadeOut(animationSpec = tween(150))
        },
        label = "collapsed-lyric",
        modifier = modifier
    ) { state ->
        if (state.line == null) {
            LyricTextLine(
                text = interludeSymbol,
                words = emptyList(),
                positionMs = 0L,
                progress = 0f,
                wordSyncEnabled = false,
                style = TextStyle(
                    color = InterludeColor,
                    fontSize = fontSize,
                    fontWeight = FontWeight.SemiBold
                ),
                marquee = false,
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            LyricTextLine(
                text = state.line.text,
                words = state.line.words,
                positionMs = positionMs,
                progress = lineProgress,
                wordSyncEnabled = wordSyncEnabled,
                style = TextStyle(
                    color = Color(0xFFE9EDF7),
                    fontSize = fontSize,
                    fontWeight = FontWeight.Medium
                ),
                marquee = true,
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private data class LyricTarget(val key: Long, val line: SyncedLine?) {
    companion object {
        fun of(line: SyncedLine?): LyricTarget =
            if (line == null) LyricTarget(-1L, null)
            else LyricTarget(line.startMs * 31L + line.text.hashCode(), line)
    }
}

@Composable
private fun CurrentLineCrossfade(
    line: SyncedLine?,
    positionMs: Long,
    progress: Float,
    wordSyncEnabled: Boolean,
    fontSize: TextUnit,
    textAlign: TextAlign,
    interludeSymbol: String,
    modifier: Modifier = Modifier
) {
    val target = remember(line) { LyricTarget.of(line) }
    AnimatedContent(
        targetState = target,
        contentKey = { it.key },
        transitionSpec = {
            (fadeIn(animationSpec = tween(240)) + scaleIn(initialScale = 0.95f, animationSpec = tween(240))) togetherWith
                (fadeOut(animationSpec = tween(170)) + scaleOut(targetScale = 1.03f, animationSpec = tween(170)))
        },
        label = "current-lyric",
        modifier = modifier
    ) { state ->
        if (state.line == null) {
            LyricTextLine(
                text = interludeSymbol,
                words = emptyList(),
                positionMs = 0L,
                progress = 0f,
                wordSyncEnabled = false,
                style = TextStyle(
                    color = InterludeColor,
                    fontSize = fontSize,
                    fontWeight = FontWeight.SemiBold
                ),
                marquee = false,
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            LyricTextLine(
                text = state.line.text,
                words = state.line.words,
                positionMs = positionMs,
                progress = progress,
                wordSyncEnabled = wordSyncEnabled,
                style = TextStyle(
                    color = Color.White,
                    fontSize = fontSize,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.2.sp
                ),
                marquee = true,
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * Renders one lyric line with:
 *  - word/segment stagger: segments ramp from dim to full color at their
 *    timestamp (plus a tiny per-segment offset), using character spans so the
 *    original spacing and word wrapping stay intact;
 *  - marquee: when the full line is wider than [modifier]'s bounds, the line is
 *    translated left by `overflow * progress`, finishing exactly at line end.
 */
@Composable
private fun LyricTextLine(
    text: String,
    words: List<WordSegment>,
    positionMs: Long,
    progress: Float,
    wordSyncEnabled: Boolean,
    style: TextStyle,
    marquee: Boolean,
    textAlign: TextAlign,
    modifier: Modifier = Modifier
) {
    val display = remember(text, words) { LyricDisplay.build(text, words) }
    val measurer = rememberTextMeasurer()
    val fullWidthPx = remember(display.text, style, measurer) {
        if (display.text.isEmpty()) 0 else {
            measurer.measure(
                text = AnnotatedString(display.text),
                style = style,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Visible
            ).size.width
        }
    }
    val animateWords = wordSyncEnabled && display.segments != null

    BoxWithConstraints(modifier = modifier.clipToBounds()) {
        val availablePx = constraints.maxWidth
        val fits = availablePx == Constraints.Infinity || fullWidthPx <= availablePx
        val overflow = if (!fits && marquee && availablePx != Constraints.Infinity) {
            (fullWidthPx - availablePx).coerceAtLeast(0)
        } else {
            0
        }
        val offsetX = if (overflow > 0) {
            -(overflow * progress.coerceIn(0f, 1f)).roundToInt()
        } else {
            0
        }
        val resolvedTextAlign = if (fits) TextAlign.Center else textAlign
        val contentModifier = if (fits) Modifier.fillMaxWidth() else Modifier
        Box(modifier = Modifier.offset { IntOffset(offsetX, 0) }) {
            if (animateWords) {
                val baseColor = style.color.takeIf { it != Color.Unspecified } ?: Color.White
                val annotated = buildAnnotatedDisplay(display, positionMs, baseColor)
                Text(
                    text = annotated,
                    style = style,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                    textAlign = resolvedTextAlign,
                    modifier = contentModifier
                )
            } else {
                Text(
                    text = display.text,
                    style = style,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                    textAlign = resolvedTextAlign,
                    modifier = contentModifier
                )
            }
        }
    }
}

@Composable
private fun DimLyricLine(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier
) {
    val measurer = rememberTextMeasurer()
    val fullWidthPx = remember(text, style, measurer) {
        if (text.isEmpty()) 0 else {
            measurer.measure(
                text = AnnotatedString(text),
                style = style,
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Visible
            ).size.width
        }
    }
    BoxWithConstraints(modifier = modifier) {
        val fits = constraints.maxWidth == Constraints.Infinity || fullWidthPx <= constraints.maxWidth
        Text(
            text = text,
            style = style,
            maxLines = 1,
            minLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (fits) TextAlign.Center else TextAlign.Start,
            modifier = if (fits) Modifier.fillMaxWidth() else Modifier
        )
    }
}

private data class DisplaySegment(
    val start: Int,
    val end: Int,
    val startMs: Long,
    val endMs: Long
)

private data class LyricDisplay(
    val text: String,
    val segments: List<DisplaySegment>?
) {
    companion object {
        private val tokenRegex = Regex("\\S+")

        fun build(text: String, words: List<WordSegment>): LyricDisplay {
            if (text.isEmpty() || words.isEmpty()) return LyricDisplay(text, null)
            val joined = words.joinToString("") { it.text }
            if (joined == text) {
                var cursor = 0
                val segments = ArrayList<DisplaySegment>(words.size)
                for (word in words) {
                    val start = cursor
                    cursor += word.text.length
                    if (word.text.isNotEmpty()) {
                        segments += DisplaySegment(start, cursor, word.startMs, word.endMs)
                    }
                }
                if (segments.isNotEmpty()) return LyricDisplay(text, segments)
            }
            // TTML/KRC spans may lose inter-word whitespace. When token counts
            // line up, pair tokens with word timings on the original text.
            val tokens = tokenRegex.findAll(text).toList()
            if (tokens.size == words.size) {
                val segments = tokens.mapIndexed { index, match ->
                    DisplaySegment(
                        start = match.range.first,
                        end = match.range.last + 1,
                        startMs = words[index].startMs,
                        endMs = words[index].endMs
                    )
                }
                return LyricDisplay(text, segments)
            }
            val joinedSquashed = joined.filterNot { it.isWhitespace() }
            val textSquashed = text.filterNot { it.isWhitespace() }
            if (joinedSquashed.isNotEmpty() && joinedSquashed == textSquashed) {
                return LyricDisplay(joined, null)
            }
            return LyricDisplay(text, null)
        }
    }
}

private fun buildAnnotatedDisplay(
    display: LyricDisplay,
    positionMs: Long,
    baseColor: Color
): AnnotatedString {
    val segments = display.segments ?: return AnnotatedString(display.text)
    return buildAnnotatedString {
        append(display.text)
        val length = display.text.length
        segments.forEachIndexed { index, segment ->
            val rampStart = segment.startMs - WORD_LEAD_MS + index * WORD_STAGGER_MS
            val lit = ((positionMs - rampStart).toFloat() / WORD_RAMP_MS).coerceIn(0f, 1f)
            val alpha = DIM_ALPHA + (1f - DIM_ALPHA) * lit
            addStyle(
                style = SpanStyle(color = baseColor.copy(alpha = alpha)),
                start = segment.start.coerceIn(0, length),
                end = segment.end.coerceIn(0, length)
            )
        }
    }
}

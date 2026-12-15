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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

private const val WORD_LEAD_MS = 140L
private const val WORD_RAMP_MS = 220f
private const val DIM_ALPHA = 0.34f
private const val SEGMENT_ENTRY_MS = 460f
private const val SEGMENT_DELAY_CAP_MS = 30f
private const val SEGMENT_TOTAL_DELAY_MS = 260f
private const val MARQUEE_END_PAUSE_MS = 400L
private const val MARQUEE_MIN_TRAVEL_MS = 500L
private val LINE_RISE = 10.dp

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

private fun marqueeProgress(line: SyncedLine?, positionMs: Long): Float {
    if (line == null) return 0f
    val span = (line.endMs - line.startMs).coerceAtLeast(1L)
    val travelBudget = (span - MARQUEE_END_PAUSE_MS).coerceAtLeast(MARQUEE_MIN_TRAVEL_MS)
    val elapsed = (positionMs - line.startMs).coerceAtLeast(0L)
    val linear = (elapsed.toFloat() / travelBudget.toFloat()).coerceIn(0f, 1f)
    return easeInOutSine(linear)
}

private fun easeInOutSine(value: Float): Float {
    val clamped = value.coerceIn(0f, 1f)
    return ((1.0 - cos(PI * clamped)) / 2.0).toFloat()
}

private fun easeOutQuart(value: Float): Float {
    val inverse = 1f - value.coerceIn(0f, 1f)
    return 1f - inverse * inverse * inverse * inverse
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
                lineStartMs = null,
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
                lineStartMs = state.line.startMs,
                progress = marqueeProgress(state.line, positionMs),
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
                lineStartMs = null,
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
                lineStartMs = state.line.startMs,
                progress = marqueeProgress(state.line, positionMs),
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
 *  - a staggered rise/fade on line entry, split into Latin words and CJK
 *    characters (so lines without word timing still animate like the Vector HUD);
 *  - karaoke alpha per timed word when word timing is available;
 *  - a marquee that eases to the end shortly before the line's time is up.
 */
@Composable
private fun LyricTextLine(
    text: String,
    words: List<WordSegment>,
    positionMs: Long,
    lineStartMs: Long?,
    progress: Float,
    wordSyncEnabled: Boolean,
    style: TextStyle,
    marquee: Boolean,
    textAlign: TextAlign,
    modifier: Modifier = Modifier
) {
    val display = remember(text, words) { LyricLineMapper.build(text, words) }
    val pieces = remember(display) { display.pieces() }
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
    val animateWords = wordSyncEnabled && display.spans != null
    val baseColor = style.color.takeIf { it != Color.Unspecified } ?: Color.White
    val risePx = with(LocalDensity.current) { LINE_RISE.toPx() }
    val segmentDelayMs = if (pieces.size < 2) {
        0f
    } else {
        minOf(SEGMENT_DELAY_CAP_MS, SEGMENT_TOTAL_DELAY_MS / (pieces.size - 1))
    }
    val lineElapsedMs = lineStartMs?.let { (positionMs - it).coerceAtLeast(0L).toFloat() }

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
        Box(modifier = Modifier.offset { IntOffset(offsetX, 0) }) {
            // Measure pieces without the remaining-width constraint so a long
            // (marquee) line keeps every piece at its intrinsic width. Centering
            // when the line fits is handled by wrapContentWidth.
            val lineModifier = if (fits) {
                Modifier
                    .fillMaxWidth()
                    .wrapContentWidth(Alignment.CenterHorizontally, unbounded = true)
            } else {
                Modifier.wrapContentWidth(Alignment.Start, unbounded = true)
            }
            Row(
                modifier = lineModifier,
                verticalAlignment = Alignment.CenterVertically
            ) {
                pieces.forEachIndexed { index, piece ->
                    val entryProgress = if (lineElapsedMs == null) {
                        1f
                    } else {
                        val delayMs = index * segmentDelayMs
                        easeOutQuart(
                            ((lineElapsedMs - delayMs) / SEGMENT_ENTRY_MS).coerceIn(0f, 1f)
                        )
                    }
                    val pieceStartMs = piece.startMs
                    val pieceStyle = if (animateWords && pieceStartMs != null) {
                        val rampStart = pieceStartMs - WORD_LEAD_MS
                        val lit = ((positionMs - rampStart).toFloat() / WORD_RAMP_MS).coerceIn(0f, 1f)
                        val alpha = DIM_ALPHA + (1f - DIM_ALPHA) * lit
                        style.copy(color = baseColor.copy(alpha = baseColor.alpha * alpha))
                    } else {
                        style
                    }
                    Text(
                        text = piece.text,
                        style = pieceStyle,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Visible,
                        textAlign = if (fits) TextAlign.Center else textAlign,
                        modifier = Modifier
                            .alignByBaseline()
                            .graphicsLayer {
                                translationY = risePx * (1f - entryProgress)
                                alpha = entryProgress
                            }
                    )
                }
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

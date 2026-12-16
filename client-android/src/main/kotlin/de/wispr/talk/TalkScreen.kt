package de.wispr.talk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.delay

private val Night = Color(0xFF060B14)
private val Mint = Color(0xFF9CFDE0)
private val Ash = Color(0xFFA2B1C9)
private val Coral = Color(0xFFFFADA3)
private val Paper = Color(0xFFF2F6FF)
internal val TalkColors = darkColorScheme(
    primary = Mint, onPrimary = Color(0xFF062626),
    background = Night, onBackground = Paper,
    surface = Color(0xFF172134), onSurface = Paper,
    onSurfaceVariant = Ash, error = Coral,
)

private enum class Controls { Ready, Call, Record, Transcribe, Retry, Result, Permission }

@Composable
internal fun TalkScreen(
    session: TalkSession,
    dictation: Dictation,
    permissionDenied: Boolean,
    onDismissPermission: () -> Unit,
    onPermission: () -> Unit,
    onStart: (Mode) -> Unit,
) {
    var about by remember { mutableStateOf(false) }
    val controls = when {
        session.phase != Phase.Idle -> Controls.Call
        dictation.recording -> Controls.Record
        dictation.processing -> Controls.Transcribe
        dictation.canRetry -> Controls.Retry
        dictation.text.isNotEmpty() -> Controls.Result
        permissionDenied -> Controls.Permission
        else -> Controls.Ready
    }
    Surface(Modifier.fillMaxSize(), color = Night) {
        BoxWithConstraints(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            val compact = maxHeight < 490.dp
            Column(
                Modifier.widthIn(max = 510.dp).fillMaxSize().padding(horizontal = 20.dp)
                    .padding(top = if (compact) 0.dp else 10.dp, bottom = if (compact) 4.dp else 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Logo()
                    Spacer(Modifier.width(8.dp))
                    Text("WISPR", fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 1.5.sp)
                    Spacer(Modifier.weight(1f))
                    when (controls) {
                        Controls.Ready -> Info { about = true }
                        Controls.Result -> TextButton(onClick = dictation::clear) { Text("Done") }
                        Controls.Call -> if (session.phase != Phase.Connecting) {
                            val color = if (session.muted) Coral else Mint
                            Box(Modifier.size(6.dp).background(color, CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(if (session.muted) "Muted" else "Mic on",
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = color, fontSize = 13.sp)
                        }
                        else -> Unit
                    }
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val available = maxHeight
                    val result = controls == Controls.Result
                    val diameter by animateDpAsState(
                        when {
                            result -> minOf(88.dp, available * .25f)
                            else -> minOf(maxWidth, available * .60f, 246.dp)
                        }, tween(380), label = "Orb size",
                    )
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = available)
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        VoiceOrb(session, dictation, Modifier.size(diameter))
                        Box(Modifier.animateContentSize(tween(300)), contentAlignment = Alignment.Center) {
                            if (result) {
                                SelectionContainer(Modifier.semantics { paneTitle = "Transcript ready" }) {
                                    Text(dictation.text, Modifier.fillMaxWidth().padding(12.dp),
                                        fontSize = 18.sp, lineHeight = 28.sp)
                                }
                            } else {
                                Status(session, dictation, permissionDenied)
                            }
                        }
                    }
                }
                Actions(controls, session, dictation, onDismissPermission, onPermission, onStart)
            }
        }
    }
    if (about) About { about = false }
}

@Composable
private fun Status(session: TalkSession, dictation: Dictation, permissionDenied: Boolean) {
    val error = dictation.error ?: session.error
    val label = when {
        permissionDenied -> "Allow microphone access in Android settings."
        error != null -> error
        dictation.recording -> "Recording"
        dictation.processing -> "Transcribing"
        else -> when (session.phase) {
            Phase.Idle -> ""
            Phase.Connecting, Phase.Waiting -> "Connecting…"
            Phase.Listening -> if (session.muted) "Tap Unmute to speak" else "Listening"
            Phase.Thinking -> "Thinking"
            Phase.Speaking -> "Speaking"
        }
    }
    Column(Modifier.widthIn(max = 305.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedContent(label, contentAlignment = Alignment.Center, label = "Voice status",
            transitionSpec = { fadeIn(tween(160, 80)) togetherWith fadeOut(tween(100)) }) { message ->
            if (message.isNotEmpty()) {
                Text(message, Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (error == null || dictation.quiet) Paper else Coral, fontWeight = FontWeight.Medium,
                    fontSize = 16.sp, lineHeight = 23.sp, textAlign = TextAlign.Center)
            }
        }
        when {
            dictation.recording -> Elapsed(dictation.started, "  /  1:30")
            dictation.processing -> Elapsed(remember { SystemClock.elapsedRealtime() }, "")
            dictation.quiet -> Text("Nothing was sent.", Modifier.padding(top = 4.dp), color = Ash, fontSize = 14.sp)
        }
        session.deadline?.let { Countdown(it) }
    }
}

@Composable
private fun Elapsed(started: Long, suffix: String) {
    val seconds by produceState(0L, started) {
        while (true) {
            val ms = SystemClock.elapsedRealtime() - started
            value = ms / 1000
            delay(1000 - ms % 1000)
        }
    }
    Text(String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60) + suffix,
        Modifier.padding(top = 5.dp), color = Ash, fontSize = 14.sp)
}

@Composable
private fun Actions(
    controls: Controls,
    session: TalkSession,
    dictation: Dictation,
    onDismissPermission: () -> Unit,
    onPermission: () -> Unit,
    onStart: (Mode) -> Unit,
) {
    val context = LocalContext.current
    // A reduced-motion setting can make a transition instantaneous. Guard
    // adjacent actions against double taps even when no frames are animated.
    var settled by remember { mutableStateOf(controls) }
    LaunchedEffect(controls) {
        if (settled != controls) {
            delay(260)
            settled = controls
        }
    }
    val transition = updateTransition(controls, label = "Voice controls")
    transition.AnimatedContent(contentAlignment = Alignment.Center,
        transitionSpec = {
            (fadeIn(tween(180, 75)) + slideInVertically(tween(215)) { it / 5 }) togetherWith
                (fadeOut(tween(105)) + slideOutVertically(tween(135)) { -it / 6 })
        }) { current ->
        // A second tap on Finish or End must not activate Send anyway or start a new call.
        val active = current == controls && current == settled && !transition.isRunning
        Row(Modifier.widthIn(max = if (current == Controls.Transcribe) 140.dp else 286.dp)
            .fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            when (current) {
                Controls.Ready -> {
                    Pill("Dictate", active, { onStart(Mode.Dictate) }) { Mic() }
                    Pill("Voice agent", active, { onStart(Mode.Agent) }, Mint) { VoiceBars() }
                }
                Controls.Record -> {
                    Pill("Cancel", active, dictation::cancel)
                    Pill("Finish", active, dictation::finish, Mint) {
                        Box(Modifier.size(12.dp).background(TalkColors.onPrimary, RoundedCornerShape(3.dp)))
                    }
                }
                Controls.Transcribe -> Pill("Cancel", active, dictation::cancel)
                Controls.Retry -> {
                    Pill("Discard", active, dictation::clear)
                    Pill(if (dictation.quiet) "Send anyway" else "Retry", active, dictation::retry, Mint)
                }
                Controls.Result -> {
                    val text = dictation.text
                    Pill("Share", active, {
                        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                        context.startActivity(Intent.createChooser(intent, null))
                    })
                    Pill("Copy", active, {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("WISPR", text))
                        if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                    }, Mint)
                }
                Controls.Call -> {
                    Pill(if (session.muted) "Unmute" else "Mute",
                        active && session.phase != Phase.Connecting && !session.changingMic,
                        session::toggleMic) { Mic(slashed = !session.muted) }
                    Pill("End", active, { session.stop() }, Coral) { HangUp() }
                }
                Controls.Permission -> {
                    Pill("Back", active, onDismissPermission)
                    Pill("Settings", active, onPermission, Mint)
                }
            }
        }
    }
}

@Composable
private fun RowScope.Pill(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    accent: Color? = null,
    icon: (@Composable () -> Unit)? = null,
) {
    val ink = if (accent == null) Paper else Night
    val fill = accent ?: TalkColors.surface
    // Put the vertical inset inside the hit area. A 40 dp pill has a 48 dp target.
    Row(
        Modifier.weight(1f).fillMaxHeight().clip(CircleShape)
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp).heightIn(min = 40.dp).background(fill, CircleShape)
            .border(1.dp, if (accent == null) Color(0xFF2C394F) else fill, CircleShape)
            .padding(vertical = 6.dp, horizontal = 10.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides if (enabled) ink else ink.copy(alpha = .55f)) {
            if (icon != null && LocalDensity.current.fontScale <= 1.3f) {
                icon()
                Spacer(Modifier.width(7.dp))
            }
            Text(label, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun Info(open: () -> Unit) {
    IconButton(open, Modifier.semantics { contentDescription = "About WISPR" }) {
        Canvas(Modifier.size(18.dp)) {
            val w = size.width
            drawCircle(Ash, w * .44f, style = Stroke(w * .073f))
            drawCircle(Ash, w * .05f, Offset(w / 2, w * .30f))
            drawLine(Ash, Offset(w / 2, w * .46f), Offset(w / 2, w * .70f), w * .08f, StrokeCap.Round)
        }
    }
}

@Composable
private fun VoiceBars() {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(17.dp)) {
        val w = size.width
        listOf(.12f, .32f, .44f, .25f, .12f).forEachIndexed { i, h ->
            val x = (.1f + i * .2f) * w
            drawLine(ink, Offset(x, center.y - w * h), Offset(x, center.y + w * h), w * .108f, StrokeCap.Round)
        }
    }
}

@Composable
private fun Countdown(deadline: Long) {
    val seconds by produceState(0L, deadline) {
        while (true) {
            val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            value = (left + 999) / 1000
            if (left == 0L) break
            delay((left - 1) % 1000 + 1)
        }
    }
    val label = if (seconds == 0L) "Timer finished"
        else String.format(Locale.ROOT, "Timer  %d:%02d", seconds / 60, seconds % 60)
    Text(label, Modifier.padding(top = 16.dp).background(TalkColors.surface, CircleShape)
        .padding(horizontal = 18.dp, vertical = 10.dp), color = Mint, fontWeight = FontWeight.Medium)
}

@Composable
private fun Logo() {
    Canvas(Modifier.size(20.dp)) {
        listOf(.14f, .32f, .46f, .25f, .12f).forEachIndexed { index, h ->
            val x = size.width * (.1f + index * .2f)
            drawLine(Brush.horizontalGradient(listOf(Mint, Color(0xFF5AE4FF), Color(0xFF98AFFF))), Offset(x, center.y - h * size.height), Offset(x, center.y + h * size.height),
                2.dp.toPx(), StrokeCap.Round)
        }
    }
}


@Composable
private fun Mic(slashed: Boolean = false) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(17.dp)) {
        val w = size.width
        val stroke = Stroke(w * .085f, cap = StrokeCap.Round)
        drawRoundRect(ink, Offset(.35f * w, .04f * w), Size(.30f * w, .55f * w),
            androidx.compose.ui.geometry.CornerRadius(.15f * w))
        drawArc(ink, 0f, 180f, false, Offset(.19f * w, .14f * w), Size(.62f * w, .62f * w), style = stroke)
        drawLine(ink, Offset(.5f * w, .76f * w), Offset(.5f * w, .95f * w), stroke.width, StrokeCap.Round)
        if (slashed) {
            val a = Offset(.12f * w, .12f * w)
            val b = Offset(.88f * w, .88f * w)
            drawLine(TalkColors.surface, a, b, stroke.width * 2.4f, StrokeCap.Round)
            drawLine(ink, a, b, stroke.width, StrokeCap.Round)
        }
    }
}

@Composable
private fun HangUp() {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(18.dp)) {
        val w = size.width
        drawPath(Path().apply {
            moveTo(.04f * w, .44f * w)
            cubicTo(.26f * w, .20f * w, .74f * w, .20f * w, .96f * w, .44f * w)
            quadraticTo(1f * w, .48f * w, .99f * w, .54f * w)
            lineTo(.94f * w, .71f * w)
            lineTo(.70f * w, .62f * w)
            lineTo(.70f * w, .47f * w)
            quadraticTo(.5f * w, .41f * w, .30f * w, .47f * w)
            lineTo(.30f * w, .62f * w)
            lineTo(.06f * w, .71f * w)
            lineTo(.01f * w, .54f * w)
            quadraticTo(0f, .48f * w, .04f * w, .44f * w)
            close()
        }, ink)
    }
}

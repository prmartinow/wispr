package de.wispr.talk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.SystemClock
import android.util.Base64
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

@Composable
internal fun TalkScreen(
    session: TalkSession,
    dictation: Dictation,
    mode: Mode,
    permissionDenied: Boolean,
    onMode: (Mode) -> Unit,
    onPermission: () -> Unit,
    onStart: () -> Unit,
) {
    var about by remember { mutableStateOf(false) }
    val agent = mode == Mode.Agent
    val inCall = session.phase != Phase.Idle
    val active = inCall || dictation.recording || dictation.processing
    val transcript = !agent && dictation.text.isNotEmpty()
    val error = if (agent) session.error else dictation.error

    Surface(Modifier.fillMaxSize(), color = Night) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 510.dp).fillMaxSize().padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Logo()
                    Spacer(Modifier.width(10.dp))
                    Text("WISPR", fontWeight = FontWeight.Bold, fontSize = 21.sp, letterSpacing = 2.sp)
                    Spacer(Modifier.weight(1f))
                    if (inCall) {
                        val muted = session.muted
                        val joining = session.phase == Phase.Connecting
                        val accent = if (joining) Ash else if (muted) Coral else Mint
                        Row(Modifier.background(accent.copy(alpha = .09f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(6.dp).background(accent, CircleShape))
                            Spacer(Modifier.width(7.dp))
                            Text(if (muted) "Muted" else if (joining) "Joining" else "Mic on",
                                color = accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                    } else if (active) {
                        TextButton(onClick = dictation::cancel) { Text("Cancel") }
                    } else {
                        IconButton({ about = true }, Modifier.semantics { contentDescription = "About WISPR" }) {
                            Canvas(Modifier.size(23.dp)) {
                                val w = size.width
                                drawCircle(Ash, w * .44f, style = Stroke(w * .073f))
                                drawCircle(Ash, w * .05f, Offset(w / 2, w * .30f))
                                drawLine(Ash, Offset(w / 2, w * .46f), Offset(w / 2, w * .70f),
                                    w * .08f, StrokeCap.Round)
                            }
                        }
                    }
                }
                if (!active) {
                    Spacer(Modifier.height(20.dp))
                    ModeSwitch(mode, onMode)
                }
                if (transcript) {
                    Transcript(dictation)
                } else {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        val available = maxHeight
                        val diameter = minOf(maxWidth, (available * .66f).coerceIn(108.dp, 375.dp))
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = available)
                                .padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            if (agent) VoiceOrb(session, Modifier.size(diameter))
                            else DictationWave(dictation, Modifier.fillMaxWidth().height(diameter))
                            Spacer(Modifier.height(18.dp))
                            val heading = when {
                                permissionDenied -> "Allow microphone"
                                error != null -> if (agent) "Can’t connect" else "Dictation paused"
                                dictation.recording -> "Recording"
                                dictation.processing -> "Transcribing…"
                                !agent -> "Voice to text"
                                else -> when (session.phase) {
                                    Phase.Idle -> "Let’s talk"
                                    Phase.Connecting, Phase.Waiting -> "Connecting…"
                                    Phase.Listening -> if (session.muted) "Muted" else "Listening"
                                    Phase.Thinking -> "Thinking"
                                    Phase.Speaking -> "Speaking"
                                }
                            }
                            Text(heading, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                fontSize = 33.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold,
                                letterSpacing = (-1).sp, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(10.dp))
                            if (dictation.recording) Elapsed(dictation.started) else {
                                val detail = when {
                                    permissionDenied -> "WISPR needs microphone access to hear you."
                                    error != null -> error
                                    dictation.processing -> "Turning your recording into text."
                                    !agent -> "Record a note, then copy or share it."
                                    !inCall -> "Speak naturally. Interrupt anytime."
                                    session.muted -> "Unmute when you’re ready to speak."
                                    session.phase == Phase.Speaking -> "Speak to interrupt."
                                    session.phase == Phase.Listening -> "Go ahead, I’m listening."
                                    else -> ""
                                }
                                Text(detail, Modifier.widthIn(max = 315.dp), color = if (error == null) Ash else Coral,
                                    textAlign = TextAlign.Center, lineHeight = 23.sp, fontSize = 16.sp)
                            }
                            session.deadline?.let { Countdown(it) }
                        }
                    }
                    when {
                        inCall -> CallControls(session)
                        dictation.recording -> Action("Finish", dictation::finish) {
                            Box(Modifier.size(16.dp).background(TalkColors.onPrimary, RoundedCornerShape(4.dp)))
                        }
                        dictation.processing -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 28.dp))
                        permissionDenied -> Action("Android settings", onPermission)
                        !agent && dictation.canRetry -> {
                            TextButton(onClick = dictation::clear) { Text("Discard recording", color = Ash) }
                            Action("Retry transcription", dictation::retry)
                        }
                        else -> Action(if (error != null) "Try again" else if (agent) "Start conversation"
                            else "Start dictation", onStart) { Mic() }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
    if (about) About { about = false }
}

@Composable
private fun ModeSwitch(mode: Mode, select: (Mode) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup().background(Color(0xFF0F1725), CircleShape)
        .border(1.dp, Color(0xFF1F2C40), CircleShape).padding(5.dp)) {
        for (item in Mode.entries) {
            val current = mode == item
            val ink = if (current) Mint else Ash
            Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                .background(if (current) Color(0xFF193A40) else Color.Transparent)
                .selectable(selected = current, role = Role.Tab, onClick = { select(item) })
                .padding(vertical = 7.dp, horizontal = 4.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(19.dp)) {
                    val w = size.width
                    if (item == Mode.Dictate) {
                        listOf(.16f, .32f, .44f, .25f, .12f).forEachIndexed { i, h ->
                            drawLine(ink, Offset((.1f + i * .2f) * w, center.y - w * h),
                                Offset((.1f + i * .2f) * w, center.y + w * h), w * .09f, StrokeCap.Round)
                        }
                    } else {
                        fun star(x: Float, y: Float, r: Float) = drawPath(Path().apply {
                            moveTo(x, y - r)
                            quadraticTo(x, y, x + r, y)
                            quadraticTo(x, y, x, y + r)
                            quadraticTo(x, y, x - r, y)
                            quadraticTo(x, y, x, y - r)
                        }, ink)
                        star(w * .41f, w * .58f, w * .43f)
                        star(w * .79f, w * .20f, w * .21f)
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(item.label, color = ink, fontSize = 15.sp, textAlign = TextAlign.Center,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun Action(label: String, onClick: () -> Unit, icon: (@Composable () -> Unit)? = null) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 62.dp)) {
        if (icon != null) {
            icon()
            Spacer(Modifier.width(10.dp))
        }
        Text(label, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
    }
}

@Composable
private fun Elapsed(started: Long) {
    val seconds by produceState(0L, started) {
        while (true) {
            value = (SystemClock.elapsedRealtime() - started) / 1000
            delay(200)
        }
    }
    Text(String.format(Locale.ROOT, "%d:%02d  /  1:30", seconds / 60, seconds % 60), color = Mint, fontSize = 17.sp)
}

@Composable
private fun ColumnScope.Transcript(dictation: Dictation) {
    val context = LocalContext.current
    val text = dictation.text
    Row(Modifier.fillMaxWidth().padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Transcript", fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = dictation::clear) { Text("New dictation") }
    }
    SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
        Text(text, Modifier.fillMaxWidth().padding(vertical = 16.dp), fontSize = 22.sp, lineHeight = 32.sp)
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(onClick = {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            context.startActivity(Intent.createChooser(intent, null))
        }, modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = TalkColors.surface, contentColor = Mint)
        ) { Text("Share", fontSize = 17.sp) }
        Button(onClick = {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("WISPR", text))
            if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
        }, modifier = Modifier.weight(1f).heightIn(min = 60.dp)) { Text("Copy", fontSize = 17.sp) }
    }
}

@Composable
private fun About(dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("About WISPR") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Dictation sends up to 90 seconds of audio to your transcription service after recording. Failed recordings can be retried until you leave the app.")
                Text("Voice agent streams audio to Phonic, which may retain audio and transcripts. Leaving the app ends the call.")
                if (BuildConfig.PUBLIC_ORIGIN.startsWith("https://")) {
                    val certificate by produceState<String?>(null) {
                        value = withContext(Dispatchers.IO) { runCatching {
                            Base64.encodeToString(DeviceIdentity.certificate.encoded, Base64.NO_WRAP)
                        }.getOrNull() }
                    }
                    Text("Only approved devices can connect. Your private key stays on this device.")
                    TextButton(onClick = {
                        checking = true
                        result = null
                        scope.launch {
                            val ready = runCatching { TalkApi.ready() }.getOrDefault(false)
                            result = if (ready) "Device approved" else "Couldn’t verify access"
                            checking = false
                        }
                    }, enabled = !checking) {
                        Text(if (checking) "Checking…" else result ?: "Check access")
                    }
                    certificate?.let { encoded ->
                        TextButton(onClick = {
                            val pem = "-----BEGIN CERTIFICATE-----\n" + encoded.chunked(64).joinToString("\n") +
                                "\n-----END CERTIFICATE-----\n"
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("WISPR public certificate", pem))
                        }) { Text("Copy public certificate") }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text("Done") } })
}

@Composable
private fun CallControls(session: TalkSession) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(
            onClick = session::toggleMic,
            enabled = session.phase != Phase.Connecting && !session.changingMic,
            modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = TalkColors.surface, contentColor = Mint),
        ) {
            Mic(slashed = !session.muted)
            Spacer(Modifier.width(9.dp))
            Text(if (session.muted) "Unmute" else "Mute", fontSize = 17.sp)
        }
        Button({ session.stop() }, Modifier.weight(1f).heightIn(min = 60.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Coral, contentColor = Night)) {
            HangUp()
            Spacer(Modifier.width(9.dp))
            Text("End", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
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
    Canvas(Modifier.size(28.dp)) {
        listOf(.14f, .32f, .46f, .25f, .12f).forEachIndexed { index, h ->
            val x = size.width * (.1f + index * .2f)
            drawLine(Brush.horizontalGradient(listOf(Mint, Color(0xFF5AE4FF), Color(0xFF98AFFF))), Offset(x, center.y - h * size.height), Offset(x, center.y + h * size.height),
                3.dp.toPx(), StrokeCap.Round)
        }
    }
}


@Composable
private fun Mic(slashed: Boolean = false) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(21.dp)) {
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
    Canvas(Modifier.size(22.dp)) {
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

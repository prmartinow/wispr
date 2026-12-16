package de.wispr.talk

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.util.Locale
import kotlinx.coroutines.delay

private val Night = Color(0xFF060B14)
private val Mint = Color(0xFFB1F9D7)
private val Ash = Color(0xFFADB8CA)
private val Coral = Color(0xFFFFADA3)
internal val TalkColors = darkColorScheme(
    primary = Mint, onPrimary = Color(0xFF0A3126),
    background = Night, onBackground = Color(0xFFF3F7F6),
    surface = Color(0xFF161F2E), onSurface = Color(0xFFF3F7F6),
    onSurfaceVariant = Ash, error = Coral,
)

@Composable
internal fun TalkScreen(
    session: TalkSession,
    settings: Settings?,
    permissionDenied: Boolean,
    onSettings: (Settings) -> Unit,
    onPermission: () -> Unit,
    onStart: () -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    val active = session.phase != Phase.Idle
    val error = session.error
    val title = when (session.phase) {
        Phase.Idle -> when {
            error != null -> "Call unavailable"
            settings == null -> "Let’s talk"
            else -> "Ready to talk"
        }
        Phase.Connecting -> "Connecting…"
        Phase.Waiting -> "Starting voice…"
        Phase.Listening -> if (session.muted) "Muted" else "Listening"
        Phase.Thinking -> "Thinking"
        Phase.Speaking -> "Speaking"
    }
    val detail = error ?: when (session.phase) {
        Phase.Idle -> if (settings == null) "Connect to your wispr server to begin."
            else "Tap Start to turn on your microphone."
        Phase.Connecting -> "Joining a private audio room."
        Phase.Waiting -> "Microphone connected. Waiting for the agent."
        Phase.Listening -> if (session.muted) "Unmute to speak." else "Go ahead. I’m listening."
        Phase.Thinking -> "Preparing a reply."
        Phase.Speaking -> if (session.muted) "Your microphone is muted." else "Speak to interrupt."
    }

    Surface(Modifier.fillMaxSize(), color = Night) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 520.dp).fillMaxSize().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Logo()
                    Spacer(Modifier.width(10.dp))
                    Text("wispr", fontWeight = FontWeight.Bold, fontSize = 23.sp, letterSpacing = (-1).sp)
                    Text(" Talk", fontSize = 23.sp, color = Mint, letterSpacing = (-0.6).sp)
                    Spacer(Modifier.weight(1f))
                    if (!active) {
                        IconButton({ editing = true }, Modifier.background(TalkColors.surface, CircleShape)
                            .semantics { contentDescription = "Connection settings" }) {
                            Sliders()
                        }
                    } else {
                        val joining = session.phase == Phase.Connecting
                        val accent = if (joining) Ash else if (session.muted) Coral else Mint
                        Row(Modifier.background(accent.copy(alpha = .09f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(6.dp).background(accent, CircleShape))
                            Spacer(Modifier.width(7.dp))
                            Text(if (session.muted) "Muted" else if (joining) "Joining" else "Mic on",
                                color = accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val available = maxHeight
                    val diameter = minOf(maxWidth, (available * .62f).coerceIn(120.dp, 380.dp))
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = available)
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        VoiceOrb(session, Modifier.size(diameter))
                        Spacer(Modifier.height(12.dp))
                        Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-1).sp, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(10.dp))
                        Text(detail, Modifier.widthIn(max = 300.dp), color = if (error == null) Ash else Coral,
                            textAlign = TextAlign.Center, lineHeight = 23.sp, fontSize = 16.sp)
                        if (permissionDenied) TextButton(onClick = onPermission) { Text("Android settings") }
                        session.deadline?.let { Countdown(it) }
                    }
                }
                if (active) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FilledTonalButton(
                            onClick = session::toggleMic,
                            enabled = session.phase != Phase.Connecting && !session.changingMic,
                            modifier = Modifier.weight(1f).heightIn(min = 60.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = TalkColors.surface, contentColor = Mint),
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
                } else {
                    Button(
                        onClick = { if (settings == null) editing = true else onStart() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                    ) {
                        Mic()
                        Spacer(Modifier.width(10.dp))
                        Text(when {
                            settings == null -> "Set up Talk"
                            error != null -> "Retry"
                            else -> "Start"
                        }, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text(if (active) "Leaving this screen ends the call." else "Microphone off",
                    Modifier.padding(top = 14.dp, bottom = 22.dp), color = Ash, fontSize = 13.sp)
            }
        }
    }

    if (editing) ConnectionDialog(settings, { editing = false }) {
        editing = false
        onSettings(it)
    }
}

@Composable
private fun ConnectionDialog(current: Settings?, dismiss: () -> Unit, save: (Settings) -> Unit) {
    var address by remember { mutableStateOf(current?.origin.orEmpty()) }
    val tokenField = remember { TextFieldState(initialText = current?.bearer.orEmpty()) }
    val token = tokenField.text.toString()
    val valid = validEndpoint(address.trim())
    val hasToken = validToken(token.trim())
    Dialog(dismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        // Keep even the text field's internal editing state out of saved instance state.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            Surface(shape = RoundedCornerShape(26.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("Connection", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    Text("The server address and token stay in memory only.",
                        color = Ash, fontSize = 14.sp, lineHeight = 20.sp)
                    OutlinedTextField(
                        value = address, onValueChange = { address = it }, singleLine = true,
                        label = { Text("Server URL") }, placeholder = { Text("https://…") },
                        isError = address.isNotBlank() && !valid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (address.isNotBlank() && !valid) {
                        Text("Use an HTTPS address without a path or query.", color = Coral, fontSize = 13.sp)
                    }
                    OutlinedSecureTextField(
                        state = tokenField,
                        label = { Text("Talk token") },
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        isError = token.isNotBlank() && !hasToken,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (token.isNotBlank() && !hasToken) {
                        Text("Paste the token alone, without the Bearer prefix.", color = Coral, fontSize = 13.sp)
                    }
                    Text("Phonic processes your voice and may retain audio and transcripts.",
                        color = TalkColors.onSurface, fontSize = 14.sp, lineHeight = 20.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = dismiss) { Text("Cancel") }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { save(Settings(address.trim(), token.trim())) },
                            enabled = valid && hasToken) { Text("Done") }
                    }
                }
            }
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
            drawLine(Mint, Offset(x, center.y - h * size.height), Offset(x, center.y + h * size.height),
                3.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
private fun Sliders() {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width
        listOf(.68f, .32f).forEachIndexed { i, x ->
            val y = w * (.28f + i * .44f)
            drawLine(Ash, Offset(.05f * w, y), Offset(.95f * w, y), 1.6.dp.toPx(), StrokeCap.Round)
            drawCircle(Mint, w * .14f, Offset(w * x, y))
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

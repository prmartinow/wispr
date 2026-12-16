package de.wispr.talk

import android.content.ClipData
import android.content.ClipboardManager
import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun About(dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("About wispr") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Dictation sends up to 90 seconds of audio to your transcription service after recording. Very quiet clips stay on your device unless you send them. You can retry failed recordings until you leave the app.")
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
                                .setPrimaryClip(ClipData.newPlainText("wispr public certificate", pem))
                        }) { Text("Copy public certificate") }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text("Done") } })
}

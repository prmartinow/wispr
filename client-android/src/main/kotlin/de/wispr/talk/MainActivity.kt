package de.wispr.talk

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal enum class Mode { Dictate, Agent }

class MainActivity : ComponentActivity() {
    private val session by lazy { TalkSession(applicationContext, lifecycleScope) }
    private val dictation by lazy { Dictation(lifecycleScope, TalkApi::transcribe) }
    private var permissionDenied by mutableStateOf(false)
    private var awaitingPermission: Mode? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val requested = awaitingPermission
        awaitingPermission = null
        if (requested == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            return@registerForActivityResult
        }
        permissionDenied = !allowed
        if (allowed) begin(requested)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        if (BuildConfig.PUBLIC_ORIGIN.startsWith("https://")) {
            lifecycleScope.launch(Dispatchers.IO) {
                // A local administrator can enroll this public certificate without
                // exporting key material or asking for microphone permission.
                runCatching { noBackupFilesDir.resolve("device.cer").writeBytes(DeviceIdentity.certificate.encoded) }
            }
        }
        setContent {
            MaterialTheme(colorScheme = TalkColors) {
                TalkScreen(
                    session, dictation, permissionDenied,
                    onDismissPermission = { permissionDenied = false },
                    onPermission = {
                        startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    },
                    onStart = ::start,
                )
            }
        }
    }

    private fun idle() = session.phase == Phase.Idle && !dictation.recording &&
        !dictation.processing && !dictation.canRetry && dictation.text.isEmpty()

    private fun start(mode: Mode) {
        if (!idle() || awaitingPermission != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        session.stop()
        dictation.clear()
        permissionDenied = false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin(mode)
        else {
            awaitingPermission = mode
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun begin(mode: Mode) {
        if (!idle()) return
        if (mode == Mode.Dictate) dictation.start() else session.start()
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            permissionDenied = false
        }
    }

    override fun onStop() {
        awaitingPermission = null
        if (session.phase != Phase.Idle) session.stop()
        dictation.cancel()
        super.onStop()
    }
}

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

class MainActivity : ComponentActivity() {
    private val session by lazy { TalkSession(applicationContext, lifecycleScope) }
    private var settings by mutableStateOf<Settings?>(null)
    private var permissionDenied by mutableStateOf(false)
    private var awaitingPermission = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!awaitingPermission || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            return@registerForActivityResult
        }
        awaitingPermission = false
        permissionDenied = !allowed
        if (allowed) settings?.let(session::start)
        else session.stop("Allow microphone access in Android settings, then retry.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        setContent {
            MaterialTheme(colorScheme = TalkColors) {
                TalkScreen(
                    session, settings, permissionDenied,
                    onSettings = { settings = it; session.stop(); permissionDenied = false },
                    onPermission = {
                        startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    },
                    onStart = ::start,
                )
            }
        }
    }

    private fun start() {
        val current = settings ?: return
        if (awaitingPermission || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        permissionDenied = false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            session.start(current)
        } else {
            awaitingPermission = true
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        awaitingPermission = false
        if (session.phase != Phase.Idle) session.stop()
        super.onStop()
    }
}

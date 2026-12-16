package de.wispr.talk

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.track.AudioTrack
import io.livekit.android.room.track.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

internal enum class Phase { Idle, Connecting, Waiting, Listening, Thinking, Speaking }

private const val AGENT = "wispr-agent"
private const val DISCONNECTED = "The call ended unexpectedly. Check your connection and retry."

// Activity-owned, main-thread state. Each attempt has one parent job covering HTTP,
// LiveKit events, microphone changes and teardown. No foreground service or auto-resume.
internal class TalkSession(private val app: Context, private val scope: CoroutineScope) {
    var phase by mutableStateOf(Phase.Idle)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var muted by mutableStateOf(false)
        private set
    var changingMic by mutableStateOf(false)
        private set
    var deadline by mutableStateOf<Long?>(null)
        private set
    private var room: Room? = null
    private var relay: RelayCall? = null
    private var session: Job? = null
    private val meter = VoiceMeter()

    fun start() {
        if (session != null) return
        phase = Phase.Connecting
        error = null
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            var failure: String? = null
            try {
                if (BuildConfig.USE_LIVEKIT) join(TalkApi.open())
                else {
                    val call = TalkApi.relay(app) { message ->
                        when (message.optString("status")) {
                            "waiting" -> phase = Phase.Waiting
                            "voice_ready", "listening", "interrupt" -> phase = Phase.Listening
                            "thinking" -> phase = Phase.Thinking
                            "speaking" -> phase = Phase.Speaking
                            "timer" -> updateTimer(message)
                        }
                    }
                    ensureActive()
                    relay = call
                    call.run()
                }
            } catch (_: TimeoutCancellationException) {
                failure = "Voice took too long to connect. Check your network and retry."
            } catch (e: CancellationException) {
                throw e
            } catch (e: TalkFailure) {
                failure = e.hint
            } catch (_: Exception) {
                failure = "Couldn’t open the audio room. Check your network and retry."
            } finally {
                if (session === coroutineContext[Job]) finish(failure, cancelAttempt = false)
            }
        }
        session = attempt
        attempt.start()
    }

    private suspend fun join(grant: Grant): Unit = coroutineScope {
        val active = LiveKit.create(app, overrides = LiveKitOverrides(okHttpClient = TalkApi.http))
        room = active
        val ready = CompletableDeferred<Boolean>()
        var next = Phase.Listening
        // Subscribe first. The agent can signal readiness while publication is in flight.
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            // Stop observing on a trusted terminal message. A following peer disconnect
            // must not turn a planned end into a connection failure.
            active.events.events.first { event ->
                if (room !== active) return@first true
                when (event) {
                    is RoomEvent.Disconnected, is RoomEvent.FailedToConnect, is RoomEvent.Reconnecting ->
                        throw TalkFailure(DISCONNECTED)
                    is RoomEvent.ParticipantDisconnected ->
                        if (event.participant.identity?.value == AGENT) throw TalkFailure(DISCONNECTED)
                    is RoomEvent.TrackSubscribed, is RoomEvent.TrackUnsubscribed,
                    is RoomEvent.TrackMuted, is RoomEvent.TrackUnmuted -> updateMeter()
                    is RoomEvent.DataReceived -> {
                        val sender = event.participant?.identity?.value ?: event.participantIdentity
                        if (sender != AGENT || event.topic != "wispr.talk" || event.data.size > 4096) return@first false
                        val message = runCatching { JSONObject(event.data.decodeToString()) }.getOrNull()
                            ?: return@first false
                        when (message.optString("status")) {
                            "call_ended" -> return@first true
                            "voice_unavailable" -> throw TalkFailure("Voice is unavailable. Try again shortly.")
                            "timer" -> updateTimer(message)
                            "voice_ready" -> ready.complete(true)
                            "listening", "thinking", "speaking" -> if (ready.isCompleted) {
                                next = when (message.getString("status")) {
                                    "thinking" -> Phase.Thinking
                                    "speaking" -> Phase.Speaking
                                    else -> Phase.Listening
                                }
                                if (phase != Phase.Connecting && phase != Phase.Waiting) showTurn(next)
                            }
                        }
                    }
                    else -> Unit
                }
                false
            }
            ready.complete(false) // Also finish cleanly if the agent ends during setup.
        }
        withTimeout(20_000) {
            active.connect(grant.url, grant.token)
            ensureActive()
            check(active.name == grant.room)
            if (!listener.isActive) return@withTimeout
            if (!active.localParticipant.setMicrophoneEnabled(true)) {
                throw TalkFailure("Couldn’t start the microphone. Check its permission and retry.")
            }
        }
        phase = Phase.Waiting
        if (withTimeout(20_000) { ready.await() } && listener.isActive) showTurn(next)
        listener.join()
    }

    private fun updateTimer(message: JSONObject) {
        if (!message.has("remaining_seconds")) return
        if (message.isNull("remaining_seconds")) {
            deadline = null
            return
        }
        val remaining = message.opt("remaining_seconds")
        if (remaining is Int && remaining >= 0) {
            deadline = SystemClock.elapsedRealtime() + remaining * 1_000L
        }
    }

    fun toggleMic() {
        val active = room
        val call = relay
        if (active == null && call == null) return
        val parent = session ?: return
        if (changingMic || phase == Phase.Connecting) return
        changingMic = true
        updateMeter()
        val enable = muted
        scope.launch(parent) {
            try {
                withTimeout(5_000) {
                    if (call != null) call.setMuted(!enable)
                    else check(active?.localParticipant?.setMicrophoneEnabled(enable) == true)
                }
                if (session === parent) muted = !enable
            } catch (_: Exception) {
                if (session === parent) stop("Couldn’t switch the microphone. The call ended for privacy. Try again.")
            } finally {
                if (session === parent) {
                    changingMic = false
                    updateMeter()
                }
            }
        }
    }

    private fun showTurn(next: Phase) {
        phase = next
        updateMeter()
    }

    private fun updateMeter() {
        val speaker = when (phase) {
            Phase.Listening -> if (muted || changingMic) null else room?.localParticipant
            Phase.Speaking -> room?.remoteParticipants?.get(Participant.Identity(AGENT))
            else -> null
        }
        val mic = speaker?.getTrackPublication(Track.Source.MICROPHONE)
        meter.follow(mic?.takeUnless { it.muted }?.track as? AudioTrack)
    }

    fun level(): Float = relay?.level() ?: meter.level()

    fun stop(hint: String? = null) = finish(hint, cancelAttempt = true)

    private fun finish(hint: String?, cancelAttempt: Boolean) {
        val job = session
        val active = room
        session = null
        room = null
        relay?.close()
        relay = null
        meter.follow(null)
        // The attempt's own finally block only needs to stop pending mic changes.
        if (cancelAttempt) job?.cancel() else job?.cancelChildren()
        try {
            active?.disconnect()
        } finally {
            active?.release()
        }
        phase = Phase.Idle
        error = hint
        deadline = null
        muted = false
        changingMic = false
    }
}

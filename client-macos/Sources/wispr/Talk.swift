#if WISPR_TALK && canImport(LiveKit)
import AppKit
import AVFoundation
import LiveKit
import SwiftUI

private final class NoTalkRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

private struct TalkGrant: Decodable {
    let url, token, room: String
}

@MainActor
final class TalkSession: NSObject, ObservableObject, NSWindowDelegate, RoomDelegate {
    enum Phase: String {
        case idle = "Ready to talk"
        case joining = "Connecting…"
        case waiting = "Starting voice…"
        case listening = "Listening"
        case thinking = "Thinking"
        case speaking = "Speaking"
        case muted = "Muted"
        case ending = "Ending call…"
    }

    @Published private var turn: Phase = .idle
    @Published private(set) var muted = false
    @Published private(set) var changing = false
    @Published private(set) var error: String?
    var phase: Phase { muted && turn == .listening ? .muted : turn }
    var active: Bool { turn != .idle }
    var ready: Bool { turn == .listening || turn == .thinking || turn == .speaking }

    private var current: Room?
    private var operation: Task<Void, Never>?
    private var timeout: Task<Void, Never>?

    // Packaging a URL does not enroll a new host for the existing client certificate.
    private var origin: URL? {
        guard let value = Bundle.main.object(forInfoDictionaryKey: "WISPR_PUBLIC_ORIGIN") as? String,
              let parts = URLComponents(string: value), let base = parts.url,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              parts.path.isEmpty, EndpointPolicy.allowedRemote(base),
              let host = parts.host, EndpointPolicy.configuredClientCertHosts().contains(host.lowercased())
        else { return nil }
        return base
    }

    func start(available: Bool) {
        guard !active else { return }
        guard available else { error = "Finish dictation first."; return }
        guard let base = origin else { error = "Voice access isn’t configured on this Mac."; return }
        error = nil
        turn = .joining
        let room = Room(delegate: self)
        current = room
        timeout = Task {
            try? await Task.sleep(for: .seconds(30))
            guard !Task.isCancelled, current === room, !ready else { return }
            end("The voice agent timed out.")
        }
        operation = Task {
            guard await AVCaptureDevice.requestAccess(for: .audio) else {
                end("Allow microphone access in System Settings.")
                return
            }
            guard current === room else { return }
            do {
                var request = URLRequest(url: base.appendingPathComponent("v1/app/room"), timeoutInterval: 12)
                request.httpMethod = "POST"
                let config = URLSessionConfiguration.ephemeral
                config.urlCache = nil
                config.httpCookieStorage = nil
                config.urlCredentialStorage = nil
                let http = URLSession(configuration: config, delegate: MTLSDelegate(), delegateQueue: nil)
                defer { http.invalidateAndCancel() }
                let (data, response) = try await http.data(for: request, delegate: NoTalkRedirect())
                guard current === room else { return }
                switch (response as? HTTPURLResponse)?.statusCode {
                case 200: break
                case 401, 403: return end("This Mac isn’t approved for voice access.")
                case 409: return end("Another call is active.")
                case 429: return end("Call limit reached. Try again later.")
                default: return end("Voice service unavailable.")
                }
                let grant = try JSONDecoder().decode(TalkGrant.self, from: data)
                let prefix = "wispr-talk-"
                guard let media = URLComponents(string: grant.url), media.scheme == "wss",
                      media.host?.isEmpty == false, media.user == nil, media.password == nil,
                      media.query == nil, media.fragment == nil, !grant.token.isEmpty,
                      grant.room.hasPrefix(prefix),
                      UUID(uuidString: String(grant.room.dropFirst(prefix.count))) != nil
                else { return end("Invalid room details.") }

                try await room.connect(url: grant.url, token: grant.token)
                guard current === room else { return }
                guard room.name == grant.room else { return end("Unexpected room.") }
                // The worker waits for the microphone track before starting Phonic.
                turn = .waiting
                changing = true
                try await room.localParticipant.setMicrophone(enabled: true)
                if current === room { changing = false }
            } catch {
                if current === room { end("Couldn’t connect to the voice agent.") }
            }
        }
    }

    // Sample the active participant's existing level. No separate audio capture.
    func level() -> Double {
        guard let room = current else { return 0 }
        let value: Float
        switch phase {
        case .listening where !changing: value = room.localParticipant.audioLevel
        case .speaking:
            let agent = Participant.Identity(from: "wispr-agent")
            value = room.remoteParticipants[agent]?.audioLevel ?? 0
        default: return 0
        }
        return value.isFinite ? min(1, max(0, Double(value))) : 0
    }

    func toggleMute() {
        guard ready, !changing, let room = current else { return }
        changing = true
        operation = Task {
            do {
                try await room.localParticipant.setMicrophone(enabled: muted)
                guard current === room else { return }
                muted.toggle()
                changing = false
            } catch {
                if current === room { end("Microphone control failed.") }
            }
        }
    }

    func end(_ message: String? = nil) {
        guard let room = current else { return }
        current = nil
        timeout?.cancel()
        timeout = nil
        let pending = operation
        pending?.cancel()
        operation = nil
        turn = .ending
        Task {
            await room.disconnect()
            await pending?.value
            // A cancelled connect or publication can still finish during teardown.
            await room.disconnect()
            muted = false
            changing = false
            turn = .idle
            error = message
        }
    }

    func windowWillClose(_ notification: Notification) {
        error = nil
        end()
    }

    nonisolated func room(_ room: Room, participant: RemoteParticipant?, didReceiveData data: Data,
                          forTopic topic: String, encryptionType: EncryptionType) {
        struct Notice: Decodable { let status: String }
        guard topic == "wispr.talk", participant?.identity?.stringValue == "wispr-agent",
              let notice = try? JSONDecoder().decode(Notice.self, from: data) else { return }
        Task { @MainActor in
            guard current === room else { return }
            switch notice.status {
            case "call_ended": end()
            case "voice_unavailable": end("Voice service unavailable.")
            case "voice_ready":
                timeout?.cancel()
                turn = .listening
            case "listening" where ready: turn = .listening
            case "thinking" where ready: turn = .thinking
            case "speaking" where ready: turn = .speaking
            default: break
            }
        }
    }

    nonisolated func room(_ room: Room, didStartReconnectWithMode reconnectMode: ReconnectMode) {
        Task { @MainActor in if current === room { end("Connection lost.") } }
    }

    nonisolated func room(_ room: Room, didDisconnectWithError error: LiveKitError?) {
        Task { @MainActor in if current === room { end("Disconnected.") } }
    }

    nonisolated func room(_ room: Room, participantDidDisconnect participant: RemoteParticipant) {
        guard participant.identity?.stringValue == "wispr-agent" else { return }
        Task { @MainActor in if current === room { end("Agent disconnected.") } }
    }
}

@MainActor
struct TalkPanel: View {
    @ObservedObject var session: TalkSession
    let available: () -> Bool

    private let night = Color(wispr: 0x090D1C)
    private let mint = Color(wispr: 0x8DFFE2)
    private let coral = Color(wispr: 0xFFADA3)
    private let ash = Color(wispr: 0xADB8CA)

    private var mic: String {
        if session.muted { return "Muted" }
        switch session.phase {
        case .idle: return ""
        case .joining: return "Joining"
        case .ending: return "Ending"
        default: return "Mic on"
        }
    }

    private var detail: String {
        if let message = session.error { return message }
        switch session.phase {
        case .joining: return "Joining a private room."
        case .waiting: return "Waiting for the voice agent."
        case .thinking: return "Preparing a reply."
        case .speaking: return session.muted ? "Your microphone is muted." : "Speak to interrupt."
        case .listening: return "Go ahead. I’m listening."
        case .muted: return "Unmute to speak."
        case .ending: return "Disconnecting the microphone."
        case .idle: return "Speak naturally. Interrupt anytime."
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                HStack(spacing: 3) {
                    ForEach([10, 20, 30, 18, 9], id: \.self) { height in
                        Capsule().frame(width: 4, height: CGFloat(height))
                    }
                }
                .foregroundStyle(LinearGradient(colors: [mint, Color(wispr: 0x5AE4FF), Color(wispr: 0x98AFFF)],
                                                startPoint: .leading, endPoint: .trailing))
                .accessibilityHidden(true)
                Text("WISPR").font(.system(size: 17, weight: .bold)).tracking(1.6)
                Spacer()
                if session.active {
                    Label(mic, systemImage: session.muted ? "mic.slash" : "mic.fill")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(session.muted ? coral : session.ready ? mint : ash)
                        .padding(.horizontal, 12).padding(.vertical, 7)
                        .background(.white.opacity(0.06), in: Capsule())
                }
            }
            VoiceOrb(phase: session.error == nil ? session.phase : .muted, level: session.level)
                .frame(width: 288, height: 288)
                .accessibilityHidden(true)
            Text(session.error == nil ? session.phase.rawValue : "Call unavailable")
                .font(.system(size: 29, weight: .semibold)).tracking(-0.7)
            Text(detail).font(.system(size: 14))
                .foregroundStyle(session.error == nil ? ash : coral)
                .frame(height: 40)
            Spacer(minLength: 16)
            HStack(spacing: 12) {
                if session.active {
                    Button { session.toggleMute() } label: {
                        Label(session.muted ? "Unmute" : "Mute", systemImage: session.muted ? "mic" : "mic.slash")
                    }
                    .buttonStyle(CallButtonStyle(fill: Color(wispr: 0x1B2639), ink: mint))
                    .disabled(!session.ready || session.changing)
                    Button { session.end() } label: { Label("End", systemImage: "phone.down.fill") }
                        .buttonStyle(CallButtonStyle(fill: coral, ink: night))
                        .disabled(session.phase == .ending)
                } else {
                    Button { session.start(available: available()) } label: {
                        Label(session.error == nil ? "Start" : "Retry", systemImage: "mic.fill")
                    }
                    .buttonStyle(CallButtonStyle(fill: mint, ink: night))
                }
            }
            Text(session.active ? "Closing this window ends the call." :
                 "Phonic processes your voice and may retain audio and transcripts.")
                .font(.system(size: 12)).foregroundStyle(ash).frame(height: 44)
        }
        .multilineTextAlignment(.center)
        .padding(.horizontal, 26).padding(.top, 16).padding(.bottom, 8)
        .frame(width: 392, height: 542)
        .foregroundStyle(.white)
        .background(night)
        .preferredColorScheme(.dark)
    }
}

private struct CallButtonStyle: ButtonStyle {
    let fill: Color
    let ink: Color
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 16, weight: .semibold))
            .foregroundStyle(ink)
            .frame(maxWidth: .infinity, minHeight: 50)
            .background(fill, in: Capsule())
            .opacity(enabled ? (configuration.isPressed ? 0.75 : 1) : 0.45)
    }
}
#endif

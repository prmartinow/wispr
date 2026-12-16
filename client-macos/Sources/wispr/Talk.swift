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
    @Published var origin = ""
    @Published var secret = ""
    @Published private(set) var status = "Ready to start"
    @Published private(set) var active = false
    @Published private(set) var ready = false
    @Published private(set) var muted = false
    @Published private(set) var changing = false

    private var current: Room?
    private var operation: Task<Void, Never>?
    private var timeout: Task<Void, Never>?

    func start(available: Bool) {
        guard !active else { return }
        guard available else {
            status = "Finish dictation or retry first."
            return
        }
        guard let parts = URLComponents(string: origin.trimmingCharacters(in: .whitespacesAndNewlines)),
              parts.scheme?.lowercased() == "https", parts.host?.isEmpty == false,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              ["", "/"].contains(parts.path), let base = parts.url,
              !secret.isEmpty, secret.unicodeScalars.allSatisfy({ (33...126).contains($0.value) })
        else {
            status = "Enter an HTTPS origin and a Talk token."
            return
        }

        var request = URLRequest(url: base.appendingPathComponent("v1/talk/room"), timeoutInterval: 12)
        request.httpMethod = "POST"
        request.setValue("Bearer \(secret)", forHTTPHeaderField: "Authorization")
        secret = ""
        active = true
        status = "Connecting…"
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
                let http = URLSession(configuration: .ephemeral)
                defer { http.invalidateAndCancel() }
                let (data, response) = try await http.data(for: request, delegate: NoTalkRedirect())
                guard current === room else { return }
                switch (response as? HTTPURLResponse)?.statusCode {
                case 200: break
                case 401: return end("Talk token rejected.")
                case 409: return end("Another call is active.")
                case 503: return end("Voice service unavailable.")
                default: return end("Could not request a room.")
                }
                let grant = try JSONDecoder().decode(TalkGrant.self, from: data)
                let prefix = "wispr-talk-"
                guard let media = URLComponents(string: grant.url), media.scheme == "wss",
                      media.host?.isEmpty == false, media.user == nil, media.password == nil,
                      media.query == nil, media.fragment == nil, !grant.token.isEmpty,
                      grant.room.hasPrefix(prefix),
                      UUID(uuidString: String(grant.room.dropFirst(prefix.count))) != nil
                else { return end("Invalid Talk room.") }

                try await room.connect(url: grant.url, token: grant.token)
                guard current === room else { return }
                guard room.name == grant.room else { return end("Unexpected room.") }
                // The worker waits for the microphone track before starting Phonic.
                status = "Waiting for voice…"
                changing = true
                try await room.localParticipant.setMicrophone(enabled: true)
                if current === room { changing = false }
            } catch {
                if current === room { end("Could not connect to Talk.") }
            }
        }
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

    func end(_ message: String = "Call ended") {
        secret = ""
        guard let room = current else { return }
        current = nil
        timeout?.cancel()
        timeout = nil
        let pending = operation
        pending?.cancel()
        operation = nil
        ready = false
        status = "Disconnecting…"
        Task {
            await room.disconnect()
            await pending?.value
            // A cancelled connect or publication can still finish during teardown.
            await room.disconnect()
            muted = false
            changing = false
            active = false
            status = message
        }
    }

    func windowWillClose(_ notification: Notification) { end() }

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
                ready = true
                status = "Listening"
            case "listening", "thinking", "speaking":
                if ready { status = notice.status.capitalized }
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

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label(session.muted ? "Muted · \(session.status)" : session.status,
                  systemImage: session.muted ? "mic.slash" : "waveform")
                .font(.headline)
            if !session.active {
                TextField("HTTPS server origin", text: $session.origin)
                SecureField("Talk token for this call", text: $session.secret)
                Text("Phonic processes your voice and may retain audio and transcripts.")
                    .fixedSize(horizontal: false, vertical: true)
            }
            HStack {
                Spacer()
                if session.active {
                    Button(session.muted ? "Unmute" : "Mute") { session.toggleMute() }
                        .disabled(!session.ready || session.changing)
                    Button("End", role: .destructive) { session.end() }
                } else {
                    Button("Start") { session.start(available: available()) }
                        .buttonStyle(.borderedProminent)
                }
            }
        }
        .padding(22)
        .frame(width: 380, height: 240)
    }
}
#endif

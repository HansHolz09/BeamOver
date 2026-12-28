import SwiftUI
import UserNotifications

/// What the Mac's Wi-Fi is doing after BeamOver left a peer's network: when macOS does not rejoin, the user
/// must see it and where to fix it.
@MainActor
@Observable
final class WiFiRestoreStatus {
    static let shared = WiFiRestoreStatus()

    enum Phase: Equatable {
        case idle
        /// Nil: its name is hidden without Location access.
        case reconnecting(String?)
        /// macOS keeps trying on its own.
        case failed(String?)
    }

    private(set) var phase: Phase = .idle
    private var network: String?
    private var watch: Task<Void, Never>?

    func reconnecting(to network: String?) {
        watch?.cancel()
        self.network = network
        phase = .reconnecting(network)
    }

    func clear() {
        watch?.cancel()
        watch = nil
        phase = .idle
    }

    /// Until the Wi-Fi has an address again (macOS auto-join or the user), at most 15 minutes. Starts
    /// auto-join again every 30 s.
    func failed(joined: [String]) {
        phase = .failed(network)
        notify()
        watch?.cancel()
        watch = Task { @MainActor in
            let deadline = Date().addingTimeInterval(15 * 60)
            var round = 0
            while !Task.isCancelled, Date() < deadline {
                if WiFi.isBack(excluding: joined) {
                    beamOverLog.info("Mac join: Wi-Fi is back")
                    break
                }
                round += 1
                if round % 10 == 0 { await WiFi.kickAutoJoin() }
                try? await Task.sleep(for: .seconds(3))
            }
            if !Task.isCancelled { phase = .idle }
        }
    }

    var message: String? {
        switch phase {
        case .idle: nil
        case .reconnecting(let name?): String(localized: "Reconnecting to “\(name)” …", comment: "Mac, after a transfer over the other device's Wi-Fi; %@ is the user's own Wi-Fi network")
        case .reconnecting(nil): String(localized: "Reconnecting to your Wi-Fi …", comment: "Mac, after a transfer over the other device's Wi-Fi")
        case .failed(let name?): String(localized: "Couldn't reconnect to “\(name)”", comment: "Mac, after a transfer over the other device's Wi-Fi; %@ is the user's own Wi-Fi network")
        case .failed(nil): String(localized: "Couldn't reconnect to your Wi-Fi", comment: "Mac, after a transfer over the other device's Wi-Fi")
        }
    }

    private func notify() {
        let content = UNMutableNotificationContent()
        content.title = message ?? ""
        content.body = String(localized: "BeamOver left the other device's Wi-Fi, but macOS hasn't rejoined your network yet. Choose it in the Wi-Fi menu or in Wi-Fi settings.", comment: "Mac notification when the Wi-Fi did not come back after a transfer")
        let request = UNNotificationRequest(identifier: "wifi-restore", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }
}

struct WiFiRestoreBanner: View {
    private var status = WiFiRestoreStatus.shared

    var body: some View {
        if let message = status.message {
            HStack(spacing: 8) {
                if case .reconnecting = status.phase {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: "wifi.exclamationmark").foregroundStyle(.orange)
                }
                Text(message).font(.callout)
                Spacer(minLength: 0)
                if case .failed = status.phase {
                    Button(String(localized: "Open Wi-Fi Settings", comment: "Button: opens System Settings › Wi-Fi")) {
                        SystemSettings.open(SystemSettings.wifi)
                    }
                    .controlSize(.small)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
            .transition(.card)
        }
    }

    /// For the parent's `.animation(_:value:)`, since the status changes outside any transaction.
    @MainActor static var shown: Bool { WiFiRestoreStatus.shared.message != nil }
}

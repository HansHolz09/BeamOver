import SwiftUI
import Intents
import os

/// `log stream --predicate 'subsystem == "dev.hansholz.beamover" AND category == "Share"'`
let shareLog = Logger(subsystem: "dev.hansholz.beamover", category: "Share")

/// Keyed by what stays the same across networks and restarts: `NearbyPeer.id`, or "ls:" + a LocalSend device's
/// certificate fingerprint.
enum SuggestedDevice: Hashable {
    case beamOver(key: String)
    case localSend(fingerprint: String)

    private static let localSendPrefix = "ls:"

    static func beamOver(deviceId: String) -> SuggestedDevice? {
        NearbyPeer.key(deviceId: deviceId).map { .beamOver(key: $0) }
    }

    init?(key: String) {
        if key.hasPrefix(Self.localSendPrefix) {
            let fingerprint = String(key.dropFirst(Self.localSendPrefix.count))
            guard !fingerprint.isEmpty else { return nil }
            self = .localSend(fingerprint: fingerprint)
        } else if key.hasPrefix("id:") {
            self = .beamOver(key: key)
        } else {
            return nil
        }
    }

    var isLocalSend: Bool {
        if case .localSend = self { true } else { false }
    }

    var key: String {
        switch self {
        case .beamOver(let key): key
        case .localSend(let fingerprint): Self.localSendPrefix + fingerprint
        }
    }
}

/// Puts devices into the top row of the system share sheet: each successful send donates a send-message
/// interaction, and choosing it opens the share extension with `NSExtensionContext.intent` set to it. The
/// donated keys are kept, so donations can be deleted again.
@MainActor
enum ShareSuggestions {
    private static let defaults = UserDefaults(suiteName: ShareInbox.appGroup) ?? .standard
    private static let donatedKey = "shareSuggestions"
    /// The share sheet wants at least 360 px; 120 pt at 3x.
    private static let avatarSize: CGFloat = 120

    private static var donated: [String: String] {
        get { defaults.dictionary(forKey: donatedKey) as? [String: String] ?? [:] }
        set { defaults.set(newValue, forKey: donatedKey) }
    }

    static var hasBeamOverDevices: Bool { donated.keys.compactMap(SuggestedDevice.init(key:)).contains { !$0.isLocalSend } }

    /// Not on macOS: a device picked in the share menu did not reliably reach the extension.
    static func donate(_ device: SuggestedDevice, name: String) {
        #if !os(macOS)
        let key = device.key
        let image = avatar(name: name, localSend: device.isLocalSend)
        let person = INPerson(personHandle: INPersonHandle(value: key, type: .unknown), nameComponents: nil, displayName: name,
                              image: image, contactIdentifier: nil, customIdentifier: key)
        let intent = INSendMessageIntent(recipients: [person], outgoingMessageType: .outgoingMessageText, content: nil,
                                         speakableGroupName: nil, conversationIdentifier: key, serviceName: nil, sender: nil, attachments: nil)
        let interaction = INInteraction(intent: intent, response: nil)
        interaction.direction = .outgoing
        // One group per device, so forgetting it deletes all of its donations at once.
        interaction.groupIdentifier = key
        donated[key] = name
        interaction.donate { error in
            if let error {
                shareLog.error("Suggestion for \(key, privacy: .public) not donated: \(error.localizedDescription, privacy: .public)")
            } else {
                shareLog.info("Suggestion donated: \(key, privacy: .public) \(name, privacy: .public)")
            }
        }
        #endif
    }

    static func donateBeamOver(deviceId: String, name: String) {
        guard let device = SuggestedDevice.beamOver(deviceId: deviceId) else { return }
        donate(device, name: name)
    }

    nonisolated static func device(from intent: INSendMessageIntent) -> (device: SuggestedDevice, name: String)? {
        let recipient = intent.recipients?.first
        guard let key = intent.conversationIdentifier ?? recipient?.customIdentifier,
              let device = SuggestedDevice(key: key) else { return nil }
        let name = recipient?.displayName ?? ""
        return (device, name.isEmpty ? String(localized: "Device", comment: "Fallback name of a suggested device without a name") : name)
    }

    static func forgetBeamOverDevices() {
        forget { !$0.isLocalSend }
    }

    static func forgetLocalSendDevices() {
        forget { $0.isLocalSend }
    }

    private static func forget(where matches: (SuggestedDevice) -> Bool) {
        var remaining = donated
        for key in remaining.keys {
            guard let device = SuggestedDevice(key: key), matches(device) else { continue }
            remaining[key] = nil
            INInteraction.delete(with: key) { error in
                if let error {
                    shareLog.error("Suggestion \(key, privacy: .public) not deleted: \(error.localizedDescription, privacy: .public)")
                } else {
                    shareLog.info("Suggestion deleted: \(key, privacy: .public)")
                }
            }
        }
        donated = remaining
    }

    private static func avatar(name: String, localSend: Bool) -> INImage? {
        let renderer = ImageRenderer(content: SuggestionAvatar(name: name, size: avatarSize, localSend: localSend))
        renderer.scale = 3
        return renderer.pngData.map { INImage(imageData: $0) }
    }
}

/// Materials do not render off screen, so the LocalSend badge is a plain white disc.
private struct SuggestionAvatar: View {
    let name: String
    let size: CGFloat
    let localSend: Bool

    var body: some View {
        PeerAvatar(name: name, size: size, font: .system(size: size * 0.36, weight: .semibold))
            .overlay(alignment: .bottomTrailing) {
                if localSend {
                    Image(.localSendLogo)
                        .resizable()
                        .scaledToFit()
                        .foregroundStyle(.black.opacity(0.8))
                        .frame(width: size * 0.2, height: size * 0.2)
                        .frame(width: size * 0.32, height: size * 0.32)
                        .background(.white, in: .circle)
                }
            }
            .frame(width: size, height: size)
    }
}

import Foundation
import BeamOverCore

/// The words for what the shared core, which has no user-facing language, reports as codes. The app and the
/// share extension each look them up in their own bundle.
enum L10n {
    static func text(_ code: FailureCode) -> String {
        switch code {
        case FailureCode.declined: String(localized: "Declined", comment: "Transfer state: the receiver said no")
        case FailureCode.cancelledByReceiver: String(localized: "Cancelled by the receiver")
        case FailureCode.cancelledBySender: String(localized: "Cancelled by the sender")
        case FailureCode.timedOut: String(localized: "Timed out")
        case FailureCode.connectionLost: String(localized: "Connection lost")
        case FailureCode.busy: String(localized: "Busy with another transfer")
        case FailureCode.noDirectConnection: String(localized: "No direct connection possible")
        case FailureCode.continuedInApp: String(localized: "Continuing in the BeamOver app", comment: "The share extension handed the transfer over to the app")
        case FailureCode.filesMismatch: String(localized: "The files don't match the offer")
        case FailureCode.invalidOffer: String(localized: "Invalid offer", comment: "A malformed file offer from another device")
        case FailureCode.invalidFileList: String(localized: "Invalid file list")
        case FailureCode.invalidChannel: String(localized: "Invalid channel", comment: "Bluetooth L2CAP channel")
        case FailureCode.missingAddress: String(localized: "Address missing", comment: "Network address of the other device")
        case FailureCode.invalidPort: String(localized: "Invalid port", comment: "Network port")
        case FailureCode.invalidAddress: String(localized: "Invalid address", comment: "Network address")
        case FailureCode.missingWifi: String(localized: "Wi-Fi details missing")
        case FailureCode.invalidWifi: String(localized: "Invalid Wi-Fi network")
        case FailureCode.invalidWifiPassword: String(localized: "Invalid Wi-Fi password")
        case FailureCode.noSpace: String(localized: "Not enough free space on the receiving device")
        case FailureCode.wrongDevice: String(localized: "This isn’t the device you chose.", comment: "Transfer failed: another device answered than the one that was tapped")
        case FailureCode.notSaved: String(localized: "The receiving device couldn't save the files", comment: "Transfer failed: the receiver got the files but its storage refused to keep them")
        default: String(localized: "Failed", comment: "Transfer state: generic failure")
        }
    }

    static func text(_ error: ValidationError) -> String { text(error.failure) }

    /// Our own wording for a code we know, else the peer's text.
    static func reason(of failure: BeamOverMessage.Failure) -> String {
        failure.failureCode.map(text) ?? String(failure.reason.prefix(120))
    }

    static func text(_ note: RouteNote) -> String {
        note == RouteNote.bluetoothSlow
            ? String(localized: "via Bluetooth (slow)", comment: "Shown under a running transfer: the route, and that it takes a while")
            : String(localized: "via Bluetooth", comment: "Shown under a running transfer: the route the files take")
    }

    static func text(_ end: DeadEnd, peer: String) -> String {
        switch end {
        case DeadEnd.notSameWifi: String(localized: "Not on the same Wi-Fi")
        case DeadEnd.wifiOff: String(localized: "Wi-Fi is off – please turn it on")
        case DeadEnd.peerWifiOff: String(localized: "Wi-Fi is off on \(peer)", comment: "%@ is a device name")
        case DeadEnd.filesTooLarge: String(localized: "No Wi-Fi connection to \(peer) possible, and the files are too large for Bluetooth", comment: "%@ is a device name")
        default: String(localized: "Can't connect to \(peer)", comment: "%@ is a device name")
        }
    }

    #if os(macOS)
    /// `needsLocation`: only Location access keeps the Mac from joining an Android device's Wi-Fi.
    static func text(_ end: DeadEnd, to info: PeerInfo, needsLocation: Bool) -> String {
        guard needsLocation, info.platform == Platform.android, end != DeadEnd.peerWifiOff else { return text(end, peer: info.name) }
        return String(localized: "For this, BeamOver has to join \(info.name)’s Wi-Fi, which needs Location access. Allow it in BeamOver › Settings › Connections.", comment: "%@ is an Android device's name. “Connections” is a page of BeamOver's settings on the Mac")
    }
    #endif

    static var connecting: String { String(localized: "Connecting …", comment: "Transfer state") }
    static var preparing: String { String(localized: "Preparing …") }
    static var sending: String { String(localized: "Sending …", comment: "Transfer state") }
    static var sent: String { String(localized: "Sent", comment: "Transfer state: done") }
    static func sent(files count: Int) -> String {
        count == 1 ? sent : String(localized: "\(count) files sent", comment: "Transfer state: done")
    }
    /// The receiver took or kept only some of them.
    static func sent(files count: Int, of all: Int) -> String {
        String(localized: "\(count) of \(all) files sent", comment: "Transfer state: only some of the files arrived; %1$lld is the smaller number")
    }
    static var cancelled: String { String(localized: "Cancelled", comment: "Transfer state") }
    static var cancelledInBackground: String { String(localized: "Cancelled in the background", comment: "Transfer state: iOS ended the app's background time") }
    static var waitingForAnswer: String { String(localized: "Waiting for an answer", comment: "Incoming files: waiting for the user to accept or decline") }
    static var waitingForConfirmation: String { String(localized: "Waiting for confirmation …", comment: "All bytes are out; the receiver has yet to confirm") }
    static var saving: String { String(localized: "Saving …", comment: "Transfer state: the last bytes are being written") }
    static var savedInFiles: String {
        #if os(iOS)
        String(localized: "Saved in Files › BeamOver", comment: "Transfer done. “Files” is the iOS Files app: use its name in your language")
        #else
        String(localized: "Saved in Downloads", comment: "Transfer done on a Mac. “Downloads” is the Downloads folder in the Finder: use its name in your language")
        #endif
    }
    static var pinRequired: String { String(localized: "PIN required") }
    static var connectingViaBluetooth: String { String(localized: "Connecting via Bluetooth …", comment: "Transfer state") }
    static var waitingForOtherTransfer: String { String(localized: "Waiting for another transfer …", comment: "Transfer state: another transfer of this device uses the Wi-Fi") }
    static func waiting(for peer: String) -> String { String(localized: "Waiting for \(peer) …", comment: "Transfer state; %@ is a device name") }
    static func connecting(to peer: String) -> String { String(localized: "Connecting to \(peer) …", comment: "Transfer state; %@ is a device name") }
    static func joiningWifi(of peer: String) -> String { String(localized: "Connecting to \(peer)’s Wi-Fi …", comment: "Transfer state: joining the hotspot of device %@") }
    static func joiningWifi(of peer: String, attempt: Int, of attempts: Int) -> String {
        String(localized: "Connecting to \(peer)’s Wi-Fi … (attempt \(attempt)/\(attempts))", comment: "Transfer state: joining the hotspot of device %1$@, attempt %2$lld of %3$lld")
    }
    /// Nil if there were no folders among what the user picked, dropped or opened.
    static func folders(_ count: Int, besideFiles: Bool) -> String? {
        guard count > 0 else { return nil }
        return besideFiles
            ? String(localized: "\(count) folders were left out. Folders can't be sent.", comment: "Some of the dropped or chosen items were folders; the files were taken")
            : String(localized: "Folders can't be sent. Compress the folder or choose the files in it.", comment: "Only folders were dropped or chosen. “Compress” is the Finder's and the Files app's command that makes a .zip")
    }

    static var clearHistoryNote: String {
        #if os(iOS)
        String(localized: "Received texts can't be restored. Received files stay in Files › BeamOver.", comment: "Asked before the history is cleared. “Files” is the iOS Files app: use its name in your language")
        #else
        String(localized: "Received texts can't be restored. Received files stay in your Downloads folder.", comment: "Asked before the history is cleared on a Mac. “Downloads” is the Downloads folder in the Finder: use its name in your language")
        #endif
    }

    static func isSending(_ peer: String, _ what: String) -> String {
        String(localized: "\(peer) is sending \(what)", comment: "%1$@ device name, %2$@ a file name or “3 files”")
    }

    /// `spoken`: the digits one by one, for VoiceOver.
    static func code(_ code: String, spoken: Bool = false) -> String {
        let digits = spoken ? code.map(String.init).joined(separator: " ") : "\(code.prefix(3)) \(code.dropFirst(3))"
        return String(localized: "Code \(digits)", comment: "Six digits both users can compare while files are offered, e.g. “Code 123 456”. For VoiceOver the digits come one by one")
    }
    static var compareCode: String {
        String(localized: "Same code on both devices? Then nobody is in between.", comment: "Below the code on an incoming offer of an unknown device: comparing it shows whether somebody listens in")
    }
    static var localSendNamesake: String {
        String(localized: "This LocalSend device has the name of another device you know.", comment: "Shown on the question of a LocalSend device BeamOver doesn't know, but whose name belongs to one it knows")
    }
    static var namesake: String {
        String(localized: "New device with a known name. Compare the code.", comment: "Warning on a transfer with a device BeamOver doesn't know, but whose name belongs to one it knows")
    }
    static var encrypted: String { String(localized: "Transfers are end-to-end encrypted", comment: "Line in the settings") }
    static var licenses: String { String(localized: "Open-Source Licenses", comment: "Settings: opens the licenses of the software and pictures of others in BeamOver") }

    static var tooManyFiles: String { String(localized: "Too many files at once", comment: "Transfer state: an incoming offer was refused because of its number of files") }

    static func files(_ count: Int) -> String { String(localized: "\(count) files", comment: "Number of files in a transfer") }

    static func bytes(_ count: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: count, countStyle: .file)
    }

    static func speed(_ bytesPerSecond: Int64) -> String {
        let size = bytes(bytesPerSecond)
        return String(localized: "\(size)/s", comment: "Transfer speed; %@ is a size like 2.4 MB")
    }

    static func percent(done: Int64, total: Int64) -> String {
        Format.shared.fraction(done: done, total: total).formatted(.percent.precision(.fractionLength(0)).rounded(rule: .down))
    }

    static func remaining(seconds: Double) -> String {
        let rounded = seconds < 60 ? seconds.rounded(.up) : (seconds / 60).rounded(.up) * 60
        let time = Duration.seconds(rounded).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .abbreviated, maximumUnitCount: 2))
        return String(localized: "\(time) left", comment: "Remaining time of a transfer; %@ is a duration like 2 min")
    }

    static var fileFallbackName: String { String(localized: "File", comment: "Fallback name for a received file without a usable name") }
}

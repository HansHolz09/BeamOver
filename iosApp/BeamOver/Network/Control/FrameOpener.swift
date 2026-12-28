import Foundation
import BeamOverCore

/// Gives the frames of one connection to its channel in the order they arrived. Small ones right away, so that the next chunk already meets
/// the channel's new state; long texts (up to 2 MB packed) are opened, inflated and parsed off the main actor.
@MainActor
final class FrameOpener {
    private static let inlineLimit = 16 * 1024
    private let channel: AppleSecureChannel
    private var waiting = 0
    private var last: Task<Void, Never>?

    init(_ channel: AppleSecureChannel) { self.channel = channel }

    /// The next frame may have at most this many bytes.
    var maxFrame: Int32 { channel.maxFrame }

    func open(_ frame: Data, _ handle: @escaping @MainActor (SecureEvent) -> Void) {
        if waiting == 0, frame.count <= Self.inlineLimit { return handle(channel.receive(frame: frame)) }
        waiting += 1
        let previous = last
        let job = UncheckedSendable((channel, frame))
        last = Task {
            await previous?.value
            let event = await Task.detached(priority: .userInitiated) { UncheckedSendable(job.value.0.receive(frame: job.value.1)) }.value.value
            waiting -= 1
            handle(event)
        }
    }

    /// Until every frame given so far was handled.
    func settled() async {
        if waiting > 0 { await last?.value }
    }
}

extension PeerInfo {
    /// The peer chose its name itself, and it is shown inside sentences.
    var withSafeName: PeerInfo {
        doCopy(version: version, id: id, name: Format.shared.safeDisplayName(name: name), platform: platform, networks: networks, caps: caps, kind: kind)
    }
}

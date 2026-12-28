import Foundation
import BeamOverCore

enum SendContent: Sendable {
    case text(plain: String, html: String?)
    case files([OpenedFile])
}

/// What a send needs from the app or the share sheet.
@MainActor
protocol SendHost: AnyObject {
    var identity: Identity { get }
    var ble: BleHub { get }
    var lan: LanHub { get }
    /// Nil where joining another device's Wi-Fi is not possible: the routes from the first one that needs it are then left out.
    func hotspotRoute(owner: String) -> (any HotspotRoute)?
    /// The error a send without a route left ends with, and what its receiver is told.
    func deadEnd(_ end: NoRouteLeft) async -> (error: Error, code: FailureCode)
}

/// Keeps the app going while a send runs; the share sheet has nothing like it.
@MainActor
protocol SendHold: AnyObject {
    func continueInBackground(title: String, subtitle: String, bytes: Int64, bluetooth: Bool)
    func progress(_ done: Int64, _ total: Int64)
}

/// One send to a BeamOver device, from the app or the share sheet: control link, then the text, or a route (`RouteNegotiation`) and the
/// files.
@MainActor
final class PeerSend {
    let sid = Ids.shared.session()
    /// The device that proved to be the wanted one.
    private(set) var receiver: PeerInfo?
    weak var hold: (any SendHold)?
    var update: (TransferState) -> Void = { _ in }

    private let host: any SendHost
    private let path: ControlPath
    private var tag: String { "Send \(sid)" }
    private var check: PeerCheck?
    private var refusal: BeamOverError?

    init(host: any SendHost, peer: NearbyPeer) {
        self.host = host
        path = ControlPath(peer: peer, ble: host.ble, lan: host.lan, identity: host.identity, tag: "Send \(sid)")
    }

    /// `prepare` may still have to load or open the content: the link to the device is set up meanwhile.
    func run(_ prepare: @escaping @Sendable () async throws -> SendContent) async throws {
        do {
            show(TransferState(phase: .connecting, detail: L10n.connecting))
            let (connected, content) = try await path.open(
                waiting: { [weak self] in self?.show(TransferState(phase: .connecting, detail: L10n.preparing)) }, prepare: prepare)
            reached(connected)
            switch content {
            case .text(let plain, let html): try await sendText(plain: plain, html: html, over: connected)
            case .files(let files): try await sendFiles(files, over: connected)
            }
        } catch {
            throw refusal ?? error
        }
    }

    /// The receiver ended this session over another connection. The caller cancels the task of `run`, which then throws `error`.
    func receiverEnded(_ error: BeamOverError) { refusal = error }

    private func reached(_ connected: Connected) {
        let peer = connected.peer
        receiver = peer
        check = PeerCheck(code: connected.link.code, isNamesake: host.identity.isNamesake(peer), stays: host.identity.isNewContact(peer.id))
    }

    private func show(_ state: TransferState) {
        var state = state
        if let check, check.stays || state.phase == .waiting { state.check = check }
        update(state)
    }

    private func arrived(at peer: PeerInfo, _ detail: String) {
        host.identity.reached(peer)
        show(TransferState(phase: .done, detail: detail))
        ShareSuggestions.donateBeamOver(deviceId: peer.id, name: peer.name)
    }

    private func sendText(plain: String, html: String?, over connected: Connected) async throws {
        defer { connected.link.close() }
        show(TransferState(phase: .transferring, detail: L10n.sending))
        try await connected.link.send(BeamOverMessage.Text(plain: plain, html: html))
        _ = try await connected.link.expect(BeamOverMessage.Ack.self, timeout: 10)
        arrived(at: connected.peer, L10n.sent)
    }

    private func sendFiles(_ files: [OpenedFile], over connected: Connected) async throws {
        let total = files.reduce(Int64(0)) { $0 + $1.meta.size }
        hold?.continueInBackground(title: L10n.sending, subtitle: connected.peer.name, bytes: total, bluetooth: false)
        let routes = try await planned(connected, files: files, totalBytes: total)
        defer { routes.tearDown() }
        let stream: SecureStream
        do {
            stream = try await routes.connect()
            try Task.checkCancellation()
        } catch {
            beamOverLog.error("\(self.tag, privacy: .public) failed: \(error.localizedDescription, privacy: .public)")
            await report(error, to: routes)
            throw error
        }
        try await push(files, totalBytes: total, over: stream, routes: routes)
        arrived(at: routes.peer, L10n.sent(files: files.count))
    }

    /// Plans the routes for the open control link. Without a LAN route in the plan, the send goes over Bluetooth if it can.
    private func planned(_ connected: Connected, files: [OpenedFile], totalBytes: Int64) async throws -> RouteNegotiation {
        let myNetworks = Interfaces.wifiNetworks()
        let hotspot = host.hotspotRoute(owner: sid)
        let plan = { [host] (connected: Connected, overLan: Bool, offered: Set<Route>) in
            let (link, peer) = (connected.link, connected.peer)
            return RoutePlan(RouteInputs(
                me: .ios, peer: peer.platform, selfNetworks: myNetworks, peerNetworks: peer.networks,
                self: Identity.caps, peerCaps: peer.caps, totalBytes: totalBytes, lanBlocked: TestSwitches.forceHotspot,
                link: link.bluetooth?.quality, memory: host.identity.routes(to: peer.id), now: Identity.now),
                             overLan: overLan, hotspot: hotspot, offered: offered)
        }
        var connected = connected
        var first = plan(connected, connected.link.viaLan, [])
        // If nothing is left to offer, the negotiation explains why.
        if connected.link.viaLan, !first.ladder.contains(Route.lan), path.seenOnBluetooth {
            beamOverLog.info("\(self.tag, privacy: .public): no LAN route, switching to Bluetooth")
            connected.link.close()
            connected = try await path.openBluetooth(sessionId: connected.peer.id)
            reached(connected)
            first = plan(connected, false, [])
        }
        return RouteNegotiation(host: host, sid: sid, path: path, connected: connected, files: files, hotspot: hotspot, plan: first, replan: plan,
                                isTimed: check?.stays == false, moved: { [weak self] in self?.reached($0) }, update: { [weak self] in self?.show($0) })
    }

    private func push(_ files: [OpenedFile], totalBytes total: Int64, over stream: SecureStream, routes: RouteNegotiation) async throws {
        let ble = host.ble
        let bluetooth = routes.route == Route.bluetooth
        // "Slow" only if Bluetooth is the slow fallback.
        let note = bluetooth ? L10n.text(routes.bluetoothPlan.note(totalBytes: total)) : nil
        // Frees the radio for Wi-Fi. If Bluetooth carries the files, the channel lives on this link, and scanning would take airtime from it.
        if bluetooth { ble.holdScan() } else { routes.closeLinks() }
        defer { if bluetooth { ble.releaseScan() } }
        show(.moving(0, total, note: note))
        // Again: iOS may have ended it while the receiver's user was asked, and the route is known now.
        hold?.continueInBackground(title: L10n.sending, subtitle: routes.peer.name, bytes: total, bluetooth: bluetooth)
        guard let route = routes.route else { throw BeamOverError(.noDirectConnection) }
        let lessons = RouteLessons(host.identity.routes(to: routes.peer.id), tag: tag) { [identity = host.identity, id = routes.peer.id] change in
            Task { @MainActor in identity.learn(id, change) }
        }
        let legs = OutgoingLegs(stream, route: route, lessons: lessons)
        try await FilePush(legs, contest: routes.contest(legs, lessons: lessons), files: files) { [weak self] done, total in
            Task { @MainActor in
                self?.show(.moving(done, total, confirming: L10n.waitingForConfirmation, note: note))
                self?.hold?.progress(done, total)
            }
        }.run()
    }

    /// No stream stands yet, which would carry the reason itself.
    private func report(_ error: Error, to routes: RouteNegotiation) async {
        guard routes.notifyPeer, refusal == nil else { return }
        let cancelled = error is CancellationError || Task.isCancelled
        let code = cancelled ? FailureCode.cancelledBySender : error.failureCode
        let reason = cancelled ? L10n.text(FailureCode.cancelledBySender) : error.localizedDescription
        if !routes.link.isDisconnected {
            await routes.link.sendFailure(sessionId: sid, reason: reason, code: code)
        } else if cancelled {
            await path.tellFailure(to: routes.peer.id, sessionId: sid, reason: reason, code: code)
        }
    }
}

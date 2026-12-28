import Foundation
import BeamOverCore

/// The sender's side of finding a connection for the files: offers the planned routes one after the other until one stands.
@MainActor
final class RouteNegotiation {
    private(set) var connected: Connected
    var link: ControlLink { connected.link }
    var peer: PeerInfo { connected.peer }
    var bluetoothPlan: BluetoothPlan { plan.bluetooth }
    private(set) var route: Route?
    /// The receiver knows this session and should hear about a failure.
    private(set) var notifyPeer = false

    private static let askTime: Double = 60

    private let host: any SendHost
    private let sid: String
    private let path: ControlPath
    private let key = Ids.shared.streamKey()
    private let files: [OpenedFile]
    private let hotspot: (any HotspotRoute)?
    /// Plans for a link, or as if this one were a Bluetooth link.
    private let replan: (Connected, _ overLan: Bool, _ offered: Set<Route>) -> RoutePlan
    private let isTimed: Bool
    /// Another link carries the offers from now on.
    private let moved: (Connected) -> Void
    private let update: (TransferState) -> Void

    private var plan: RoutePlan
    /// Routes not tried yet, best first.
    private var ladder: [Route]
    private var offered: Set<Route> = []
    private let busyRetry = BusyRetry()
    /// Its end would end the session, until the receiver has the offer that came over the new link.
    private var formerLink: ControlLink?

    private var server: TcpServer?
    /// The receiver's connection to `server`, whenever the LAN is offered.
    private let lanStream = Pending<SecureStream>()
    private var accepting: Task<Void, Never>?
    private var stream: SecureStream?
    private var offeredAt = Date()
    private var timed = false
    private var triedLan = false
    private var triedDirect = false
    /// The receiver may still connect to our LAN server.
    private var lanPending = false

    /// `isTimed`: the receiver probably takes the files without asking its user, so how soon it answers says something about the route.
    init(host: any SendHost, sid: String, path: ControlPath, connected: Connected, files: [OpenedFile], hotspot: (any HotspotRoute)?,
         plan: RoutePlan, replan: @escaping (Connected, _ overLan: Bool, _ offered: Set<Route>) -> RoutePlan, isTimed: Bool,
         moved: @escaping (Connected) -> Void, update: @escaping (TransferState) -> Void) {
        self.host = host
        self.sid = sid
        self.path = path
        self.connected = connected
        self.files = files
        self.hotspot = hotspot
        self.plan = plan
        self.replan = replan
        self.isTimed = isTimed
        self.moved = moved
        self.update = update
        ladder = plan.ladder
    }

    func tearDown() {
        server?.close()
        accepting?.cancel()
        stream?.close()
        hotspot?.release()
        closeLinks()
    }

    /// The files go over a Wi-Fi: frees the radio.
    func closeLinks() {
        link.close()
        formerLink?.close()
    }

    func connect() async throws -> SecureStream {
        beamOverLog.info("Send \(self.sid, privacy: .public): routes \(self.ladder.map(\.name).joined(separator: ", "), privacy: .public), mine \(self.plan.inputs.selfNetworks.joined(separator: ", "), privacy: .public), peer \(self.peer.networks.joined(separator: ", "), privacy: .public)")
        beamOverLog.info("Send \(self.sid, privacy: .public): \(self.bluetoothPlan.description, privacy: .public) \(self.link.bluetooth?.quality.description ?? "LAN control", privacy: .public) learned [\(self.plan.inputs.memory.encode(), privacy: .public)]")
        guard !ladder.isEmpty else { throw await deadEnd(nil) }
        try await offerNext(first: true)
        let stream = try await firstConnection()
        self.stream = stream
        let setupMs = Int64(Date().timeIntervalSince(offeredAt) * 1000)
        beamOverLog.info("Send \(self.sid, privacy: .public): \(self.route?.name ?? "-", privacy: .public) connected after \(setupMs) ms (timed \(self.timed))")
        if let used = route {
            host.identity.learn(peer.id) { [timed] known, now in known.connected(route: used, now: now, setupMs: timed ? setupMs : 0) }
        }
        return stream
    }

    /// Nil where there is no other route to compare with, or it has failed just now.
    func contest(_ legs: OutgoingLegs, lessons: RouteLessons) -> SpeedContest? {
        guard TestSwitches.routeContest, !TestSwitches.forcePeerWifi, let route,
              let rival = RouteContest.shared.rival(inputs: plan.inputs, route: route), !offered.contains(rival) else { return nil }
        return SpeedContest(legs, lessons: lessons) { [key] in try await SecondConnection.invite(over: $0, key: key) }
    }

    private func offerNext(first: Bool = false) async throws {
        let route = ladder.removeFirst()
        offered.insert(route)
        var endpoint: TcpEndpoint?
        if route == Route.lan {
            let server = try await TcpServer.start()
            self.server = server
            accept(on: server)
            triedLan = true
            endpoint = TcpEndpoint(addresses: Ipv4.shared.addressesOf(networks: plan.inputs.selfNetworks), port: server.port)
        } else {
            server?.close() // the peer connects another way
        }
        lanPending = route == Route.lan
        hotspot?.release()
        self.route = route
        if route == Route.peerWifi { triedDirect = true }
        try await link.send(BeamOverMessage.Offer(sessionId: sid, key: key, files: files.map(\.meta), route: route, endpoint: endpoint,
                                                  wifi: nil, resume: false))
        notifyPeer = true
        offeredAt = Date()
        timed = !first || isTimed
        beamOverLog.info("Send \(self.sid, privacy: .public): offering \(route.name, privacy: .public)")
        let detail = route == Route.receiverHotspot
            ? String(localized: "\(peer.name) is opening a hotspot …", comment: "Transfer state; %@ is a device name")
            : route == Route.bluetooth ? L10n.connectingViaBluetooth : L10n.waiting(for: peer.name)
        update(TransferState(phase: .waiting, detail: detail))
    }

    /// Runs on while other routes are tried; once the LAN was given up, whatever comes of it counts no more.
    private func accept(on server: TcpServer) {
        accepting = Task {
            do {
                // The receiver may ask its user first.
                let stream = try await server.accept(key: key, timeout: Self.askTime + 120)
                if !lanPending || !lanStream.finish(.success(stream)) { stream.close() }
            } catch {
                if lanPending { lanStream.finish(.failure(error)) }
            }
        }
    }

    /// The receiver connects to our LAN server, or answers over the control link how to reach it.
    private func firstConnection() async throws -> SecureStream {
        try await withThrowingTaskGroup(of: SecureStream.self) { group in
            group.addTask { [lanStream] in try await lanStream.value() }
            group.addTask { @MainActor in try await self.followReplies() }
            defer { group.cancelAll() }
            guard let first = try await group.next() else { throw BeamOverError(L10n.cancelled) }
            return first
        }
    }

    private func followReplies() async throws -> SecureStream {
        while true {
            let message = try await nextReply()
            formerLink?.close()
            formerLink = nil
            if let ready = message as? BeamOverMessage.HotspotReady, ready.sessionId == sid, route == Route.receiverHotspot {
                if let stream = try await joinHotspot(ready) { return stream }
            } else if let need = message as? BeamOverMessage.NeedHotspot, need.sessionId == sid, need.failed == route {
                beamOverLog.info("Send \(self.sid, privacy: .public): \(self.route?.name ?? "-", privacy: .public) did not work for the receiver")
                try await tryNext(after: need.busy ? BeamOverError(.busy) : nil, receiverBusy: need.busy)
            } else if let ready = message as? BeamOverMessage.ChannelReady, ready.sessionId == sid, route == Route.bluetooth {
                if let stream = try await openChannel(ready) { return stream }
            } else if let ready = message as? BeamOverMessage.PeerWifiReady, ready.sessionId == sid, route == Route.peerWifi {
                if let stream = try await connectPeerWifi(ready) { return stream }
            } else if let failure = message as? BeamOverMessage.Failure, failure.sessionId == sid {
                notifyPeer = false // the receiver already knows
                throw BeamOverError(L10n.reason(of: failure), code: failure.failureCode)
            }
        }
    }

    private func nextReply() async throws -> BeamOverMessage {
        do {
            return try await link.next(timeout: Self.askTime + 150)
        } catch where link.isDisconnected {
            // Only an accept already on its way can still succeed.
            beamOverLog.error("Send \(self.sid, privacy: .public): control link lost while waiting")
            guard lanPending else { throw BeamOverError(connectionLost) }
            try await Task.sleep(for: .seconds(10))
            throw BeamOverError(connectionLost)
        }
    }

    /// Nil if it did not work and the next route is offered; so do `openChannel` and `connectPeerWifi`.
    private func joinHotspot(_ ready: BeamOverMessage.HotspotReady) async throws -> SecureStream? {
        guard let hotspot else { throw BeamOverError(.invalidOffer) }
        // Kotlin exports this overload as `check(ready_:)`, next to the one for ChannelReady.
        if let invalid = OfferValidator.shared.check(ready_: ready) { throw BeamOverError(invalid.failure) }
        beamOverLog.info("Send \(self.sid, privacy: .public): hotspot ready, endpoint \(ready.endpoint.addresses.joined(separator: ", "), privacy: .public):\(ready.endpoint.port)")
        let gone = LinkLossWatch()
        do {
            try await hotspot.reserve(hasOther: !ladder.isEmpty) {
                self.update(TransferState(phase: .waiting, detail: L10n.waitingForOtherTransfer))
                self.timed = false // this wait is not the route's setup time
                if let lost = gone.check(self.link.isDisconnected) { throw BeamOverError(lost) }
                try await self.throwIfReceiverGaveUp()
            }
        } catch where notifyPeer && error.failureCode == .busy && !ladder.isEmpty {
            // Another transfer has this device's Wi-Fi: that says nothing about the route to this peer.
            beamOverLog.info("Send \(self.sid, privacy: .public): the Wi-Fi is taken by another transfer, trying the next route")
            await leaveHotspot(busy: true)
            try await offerNext()
            return nil
        }
        update(TransferState(phase: .joining, detail: L10n.joiningWifi(of: peer.name)))
        do {
            let watch = LinkLossWatch()
            return try await unlessReceiverGivesUp { [self] in
                try await hotspot.connect(
                    to: ready, key: key,
                    retrying: { update(TransferState(phase: .joining, detail: L10n.joiningWifi(of: peer.name, attempt: $0, of: $1))) },
                    joined: { update(TransferState(phase: .joining, detail: L10n.connecting(to: peer.name))) },
                    giveUp: { @MainActor [link] in watch.check(link.isDisconnected) })
            }
        } catch {
            try Task.checkCancellation()
            try await throwIfReceiverGaveUp()
            // A dismissed dialog is the user's answer; otherwise there may be another way.
            if hotspot.isRefusal(error) || link.isDisconnected { throw error }
            beamOverLog.error("Send \(self.sid, privacy: .public): could not join \(ready.wifi.ssid, privacy: .public): \(error.localizedDescription, privacy: .public)")
            if !ladder.isEmpty { await leaveHotspot(busy: false) }
            try await tryNext(after: error)
            return nil
        }
    }

    /// The receiver first, so it tears its network down.
    private func leaveHotspot(busy: Bool) async {
        try? await link.send(BeamOverMessage.NeedHotspot(sessionId: sid, failed: Route.receiverHotspot, unseen: false, busy: busy))
    }

    private func openChannel(_ ready: BeamOverMessage.ChannelReady) async throws -> SecureStream? {
        if let invalid = OfferValidator.shared.check(ready: ready) { throw BeamOverError(invalid.failure) }
        update(TransferState(phase: .connecting, detail: L10n.connectingViaBluetooth))
        do {
            guard let bluetooth = link.bluetooth else { throw BeamOverError(.invalidChannel) }
            return try await unlessReceiverGivesUp { [key] in try await L2cap.connect(via: bluetooth, psm: ready.psm, key: key) }
        } catch {
            try Task.checkCancellation()
            try await throwIfReceiverGaveUp()
            if link.isDisconnected { throw error }
            // The next offer makes the receiver stop listening.
            beamOverLog.error("Send \(self.sid, privacy: .public): no L2CAP channel to psm \(ready.psm): \(error.localizedDescription, privacy: .public)")
            try await tryNext(after: error)
            return nil
        }
    }

    private func connectPeerWifi(_ ready: BeamOverMessage.PeerWifiReady) async throws -> SecureStream? {
        if let invalid = OfferValidator.shared.check(peerWifi: ready) { throw BeamOverError(invalid.failure) }
        update(TransferState(phase: .connecting, detail: L10n.connecting(to: peer.name)))
        let onlyDirect = TestSwitches.forcePeerWifi || Ipv4.shared.sharesSubnet(a: plan.inputs.selfNetworks, b: plan.inputs.peerNetworks)
        do {
            return try await unlessReceiverGivesUp { [key] in try await PeerWifi.connect(service: ready.service, key: key, onlyDirect: onlyDirect) }
        } catch {
            try Task.checkCancellation()
            try await throwIfReceiverGaveUp()
            if link.isDisconnected { throw error }
            beamOverLog.error("Send \(self.sid, privacy: .public): no peer-to-peer Wi-Fi: \(error.localizedDescription, privacy: .public)")
            try await tryNext(after: error)
            return nil
        }
    }

    /// Runs `connect`, but not on while the receiver has given up. What it throws then is only a signal: `throwIfReceiverGaveUp` has the
    /// reason.
    private func unlessReceiverGivesUp(_ connect: @escaping @MainActor () async throws -> SecureStream) async throws -> SecureStream {
        try await withThrowingTaskGroup(of: SecureStream.self) { group in
            group.addTask { @MainActor in
                let connected = try await connect()
                self.stream = connected // closed by tearDown, whoever wins the race
                return connected
            }
            group.addTask { @MainActor [link, sid] in
                while !link.hasFailure(sessionId: sid) { try await Task.sleep(for: .milliseconds(250)) }
                throw BeamOverError(.cancelledByReceiver)
            }
            defer { group.cancelAll() }
            guard let first = try await group.next() else { throw CancellationError() }
            return first
        }
    }

    /// Then the route is not to blame, and there is nothing more to offer.
    private func throwIfReceiverGaveUp() async throws {
        do {
            try await link.throwFailureReceived(sessionId: sid)
        } catch let failure as BeamOverError {
            notifyPeer = false // the receiver already knows
            throw failure
        }
    }

    /// The route on offer did not work, here (`error`) or for the receiver (nil). `receiverBusy`: its radio serves another transfer, so
    /// the same route may work in a moment. The LAN never waits for the radio.
    private func tryNext(after error: Error?, receiverBusy: Bool = false) async throws {
        if !receiverBusy, let failed = route {
            host.identity.learn(peer.id) { known, now in known.failed(route: failed, now: now) }
        }
        if ladder.isEmpty { try await moveToBluetooth() }
        if ladder.isEmpty, receiverBusy, let route, route != Route.lan, busyRetry.again(nowMillis: monotonicMillis()) { ladder = [route] }
        guard !ladder.isEmpty else { throw await deadEnd(error) }
        try await offerNext()
    }

    /// A LAN that carries the control link but not the files, for example because of a firewall here: Bluetooth can offer the routes that
    /// were left out. Changes nothing if there is no such way.
    private func moveToBluetooth() async throws {
        guard link.viaLan, path.seenOnBluetooth, !replan(connected, false, offered).ladder.isEmpty else { return }
        beamOverLog.info("Send \(self.sid, privacy: .public): no route left over the LAN, switching to Bluetooth")
        update(TransferState(phase: .connecting, detail: L10n.connectingViaBluetooth))
        let other: Connected
        do {
            other = try await path.openBluetooth(sessionId: peer.id)
        } catch {
            try Task.checkCancellation()
            beamOverLog.error("Send \(self.sid, privacy: .public): no control link over Bluetooth: \(error.localizedDescription, privacy: .public)")
            return try await throwIfReceiverGaveUp()
        }
        do { try await throwIfReceiverGaveUp() } catch {
            other.link.close()
            throw error
        }
        formerLink = link
        connected = other
        moved(other)
        plan = replan(other, false, offered)
        ladder = plan.ladder
    }

    private func deadEnd(_ error: Error?) async -> Error {
        let end = await host.deadEnd(NoRouteLeft(peerKey: path.peer.id, peer: peer, files: files, inputs: plan.inputs, route: route, error: error,
                                                 triedLan: triedLan, triedDirect: triedDirect, leavesRoutesOut: plan.leavesRoutesOut))
        if notifyPeer {
            notifyPeer = false
            await link.sendFailure(sessionId: sid, reason: L10n.text(end.code), code: end.code)
        }
        return end.error
    }
}

/// What can be said about a send that no route works for.
struct NoRouteLeft {
    /// `NearbyPeer.id`
    let peerKey: String
    let peer: PeerInfo
    let files: [OpenedFile]
    let inputs: RouteInputs
    /// The last one offered; nil if there was none to offer.
    let route: Route?
    /// Why it failed; nil if the receiver could not take it.
    let error: Error?
    let triedLan: Bool
    let triedDirect: Bool
    let leavesRoutesOut: Bool

    static func notReached(_ peer: String) -> String {
        String(localized: "\(peer) can't reach this device on the Wi-Fi, for example because of a guest network.", comment: "%@ is a device name")
    }

    var noCommonWifi: String {
        inputs.selfNetworks.isEmpty ? String(localized: "This device isn't connected to Wi-Fi.")
            : String(localized: "\(peer.name) isn't on your Wi-Fi.", comment: "%@ is a device name")
    }
}

/// Notices a Bluetooth link that stays down for `grace` seconds: the peer app is gone.
@MainActor
private final class LinkLossWatch {
    private let grace: Double
    private var since: Date?
    init(grace: Double = 8) { self.grace = grace }

    func check(_ disconnected: Bool) -> String? {
        guard disconnected else { since = nil; return nil }
        let start = since ?? Date()
        since = start
        return Date().timeIntervalSince(start) >= grace ? connectionLost : nil
    }
}

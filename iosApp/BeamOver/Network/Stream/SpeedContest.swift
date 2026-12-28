import Foundation
import BeamOverCore

/// Finds out while files flow whether the other route is faster, and moves them there (`RouteContest` in shared/ has the rule).
/// Belongs to the task that sends.
final class SpeedContest {
    private enum Phase {
        case watching
        /// The second connection is being set up; `speed` is that of the first one before.
        case opening(since: Int64, speed: Int64)
        /// The files run over the other route; `former` is the speed on the first one.
        case trial(since: Int64, former: Int64)
    }

    /// With more than this still under way on a slow connection, sending it again is faster than waiting for it.
    private static let patienceMillis: Int64 = 3_000
    /// A connection that takes longer than this to set up won't come any more.
    private static let hopelessMillis: Int64 = 10_000

    private let legs: OutgoingLegs
    private let lessons: RouteLessons
    private let invite: @Sendable (Route) async throws -> SecondConnection.Invitation
    private var phase = Phase.watching
    private var meter = SpeedMeter()
    private var notBefore: Int64 = 0
    private var breaks: Int64 = 0

    init(_ legs: OutgoingLegs, lessons: RouteLessons, invite: @escaping @Sendable (Route) async throws -> SecondConnection.Invitation) {
        self.legs = legs
        self.lessons = lessons
        self.invite = invite
    }

    /// Called before every piece that is sent.
    func step(bytesLeft: Int64, filesLeft: Int) async throws {
        let now = monotonicMillis()
        guard meter.look(at: legs.active.stream, now: now) else { return }
        switch phase {
        case .watching:
            guard now >= notBefore, let speed = meter.speed(over: RouteContest.shared.WARM_UP_MS), isWorthIt(speed, bytesLeft, filesLeft) else { return }
            if legs.spare == nil { try await open(rival, speed: speed) } else { try await beginTrial(former: speed) }
        case .opening(let since, let speed):
            guard let (connection, route) = legs.opening, let result = connection.result else { return }
            switch result {
            case .success(let stream):
                lessons.connected(route, millis: now - since)
                legs.adopt(stream, route: route)
                if isWorthIt(speed, bytesLeft, filesLeft) { return try await beginTrial(former: speed) }
                try await settle()
            case .failure(let error):
                beamOverLog.info("Contest: no connection over \(route.name, privacy: .public): \(error.localizedDescription, privacy: .public)")
                lessons.failed(route)
                try await settle()
            }
        case .trial(let since, let former):
            let window = RouteContest.shared.TRIAL_WINDOW_MS
            guard let latest = meter.speed(last: window), let before = meter.speed(last: window, before: window) else { return }
            let verdict = RouteContest.shared.verdict(elapsedMs: now - since, latest: latest, before: before, former: former)
            if verdict == .goOn { return }
            beamOverLog.info("Contest: \(self.legs.active.route.name, privacy: .public) \(kilobytes(latest)) KB/s after \(now - since) ms against \(kilobytes(former)) KB/s, \(verdict == .stay ? "stays" : "moving back", privacy: .public)")
            if verdict == .back { try await move(leaving: latest, reached: latest) }
            try await settle()
        }
    }

    /// A connection broke, and only one is left. Every break costs seconds, so each one makes the pause longer.
    func connectionBroke() {
        breaks += 1
        pause()
    }

    /// Until the next attempt.
    private func pause() {
        phase = .watching
        notBefore = monotonicMillis() + RouteContest.shared.COOLDOWN_MS * (breaks + 1)
    }

    func end() {
        if case .opening(let since, _) = phase, let route = legs.opening?.route, monotonicMillis() - since > Self.hopelessMillis { lessons.failed(route) }
        legs.cancelOpening()
    }

    private var rival: Route { legs.active.route == Route.lan ? Route.peerWifi : Route.lan }

    private func isWorthIt(_ speed: Int64, _ bytesLeft: Int64, _ filesLeft: Int) -> Bool {
        let standing = legs.spare != nil
        let estimate = RouteContest.shared.estimate(bytesPerSecond: speed, bytesLeft: bytesLeft, filesLeft: Int32(filesLeft), rival: rival,
                                                    record: lessons.known.get(route: rival), standing: standing, now: Identity.now)
        if estimate.worthIt {
            beamOverLog.info("Contest: \(self.legs.active.route.name, privacy: .public) \(kilobytes(speed)) KB/s, \(bytesLeft) bytes left in \(estimate.stayMs) ms; \(self.rival.name, privacy: .public) \(standing ? "stands" : "to be set up", privacy: .public), \(estimate.moveMs) ms at \(kilobytes(estimate.hopedBytesPerSecond)) KB/s")
        }
        return estimate.worthIt
    }

    private func open(_ route: Route, speed: Int64) async throws {
        let invitation: SecondConnection.Invitation
        do { invitation = try await invite(route) } catch {
            beamOverLog.error("Contest: \(route.name, privacy: .public) can't be set up: \(error.localizedDescription, privacy: .public)")
            return try await settle()
        }
        // First: `connect` also cleans up what the invitation has opened, whatever becomes of it.
        legs.open(over: route, invitation.connect)
        phase = .opening(since: monotonicMillis(), speed: speed)
        try await legs.send(invitation.control)
    }

    private func beginTrial(former speed: Int64) async throws {
        try await move(leaving: speed)
        phase = .trial(since: monotonicMillis(), former: speed)
    }

    /// `reached`: what a route on trial got to; its average would count the time it took to get there.
    private func move(leaving speed: Int64, reached: Int64? = nil) async throws {
        guard let next = legs.spare else { return }
        beamOverLog.info("Contest: moving from \(self.legs.active.route.name, privacy: .public) to \(next.route.name, privacy: .public)")
        // Only to a connection that has carried files before: a new one may still disappoint, and then the first has to be there.
        if next.start != nil, legs.active.stream.backlog > speed * Self.patienceMillis / 1000 { try await legs.abandon(reached: reached) }
        try await legs.move(reached: reached)
    }

    /// The LAN connection stays as the fallback; peer-to-peer Wi-Fi would slow the LAN down.
    private func settle() async throws {
        pause()
        if legs.active.route == Route.lan || legs.spare == nil { try await legs.drop() }
    }
}

private func kilobytes(_ bytes: Int64) -> Int64 { bytes / 1000 }

/// The speed of the last two seconds, from the bytes a connection really got out.
private struct SpeedMeter {
    private static let window: Int64 = 2_000
    private static let interval: Int64 = 50
    private var samples: [(at: Int64, delivered: Int64)] = []
    private weak var stream: SecureStream?

    /// False if the last look was only just now.
    mutating func look(at stream: SecureStream, now: Int64) -> Bool {
        if stream !== self.stream {
            self.stream = stream
            samples = []
        }
        if let last = samples.last, now - last.at < Self.interval { return false }
        samples.append((now, stream.delivered))
        while samples.count > 2, now - samples[1].at >= Self.window { samples.removeFirst() }
        return true
    }

    /// Bytes per second; nil as long as it has not looked for `millis`.
    func speed(over millis: Int64) -> Int64? {
        guard let first = samples.first, let last = samples.last, last.at - first.at >= millis else { return nil }
        return (last.delivered - first.delivered) * 1000 / (last.at - first.at)
    }

    /// Of the last `millis`, or of as long a time that ended `gap` ago; nil if it has not looked for so long.
    func speed(last millis: Int64, before gap: Int64 = 0) -> Int64? {
        guard let now = samples.last?.at, let end = samples.last(where: { $0.at <= now - gap }),
              let start = samples.last(where: { $0.at <= end.at - millis }) else { return nil }
        return (end.delivered - start.delivered) * 1000 / (end.at - start.at)
    }
}

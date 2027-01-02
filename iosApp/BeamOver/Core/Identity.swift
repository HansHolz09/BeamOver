import Foundation
import BeamOverCore
#if canImport(UIKit)
import UIKit
#endif

/// This device as a control connection presents it.
struct LocalDevice: @unchecked Sendable {
    let key: DeviceKey
    let info: PeerInfo
}

/// Who this device is to others, whom it knows and what it learned about them. The key is in the Keychain, the rest in the App Group
/// defaults, so app and share extension are the same device.
@MainActor
@Observable
final class Identity {
    @ObservationIgnored private var defaults: UserDefaults

    /// iOS may start BeamOver before the first unlock after a restart: the defaults then look empty, and nothing is stored until
    /// `unlock()`.
    @ObservationIgnored private var locked: Bool

    var customName: String? {
        didSet { store(customName, "name") }
    }

    /// Nobody chose a name yet, the system only tells the model, and the user wasn't asked before.
    private(set) var asksForName: Bool

    /// The devices this one sent to. Read from disk every time: the share extension stores them too.
    private(set) var contacts: Contacts {
        get { Contacts.companion.decode(text: defaults.string(forKey: "contacts")) }
        set { store(newValue.encode(), "contacts") }
    }

    /// For BeamOver and LocalSend senders alike.
    var receiveRules: ReceiveRules {
        didSet {
            store(ReceiveRulesStore.encode(receiveRules), "receiveRules")
            scheduleEveryoneEnd()
        }
    }

    /// By BeamOver device id or LocalSend fingerprint.
    private(set) var knownDevices: KnownDevices {
        didSet { store(knownDevices.encode(), "knownDevices") }
    }

    @ObservationIgnored private var everyoneEnd: Task<Void, Never>?

    init() {
        // Before anything else asks the shared core for an id or a channel.
        CryptoKitProvider.install()
        locked = DeviceKeyStore.isLocked
        let defaults = UserDefaults(suiteName: ShareInbox.appGroup) ?? .standard
        self.defaults = defaults
        let stored = Stored(defaults)
        customName = stored.name
        asksForName = !locked && stored.asksForName
        receiveRules = stored.receiveRules
        knownDevices = stored.knownDevices
        if locked {
            beamOverLog.error("Identity: the storage is locked until the first unlock")
        } else {
            scheduleEveryoneEnd()
        }
    }

    private struct Stored {
        let name: String?
        let asksForName: Bool
        let receiveRules: ReceiveRules
        let knownDevices: KnownDevices

        @MainActor
        init(_ defaults: UserDefaults) {
            name = defaults.string(forKey: "name").flatMap { $0.isEmpty ? nil : $0 }
            asksForName = name == nil && DeviceName.isGeneric && !defaults.bool(forKey: "nameAsked") && !TestSwitches.runsUnattended
            receiveRules = ReceiveRulesStore.decode(defaults.dictionary(forKey: "receiveRules"))
            knownDevices = KnownDevices.companion.decode(text: defaults.string(forKey: "knownDevices"))
        }
    }

    /// True if the storage was locked before and is readable now.
    func unlock() -> Bool {
        guard locked, !DeviceKeyStore.isLocked else { return false }
        defaults = UserDefaults(suiteName: ShareInbox.appGroup) ?? .standard
        let stored = Stored(defaults)
        customName = stored.name
        receiveRules = stored.receiveRules
        knownDevices = stored.knownDevices
        locked = false
        asksForName = stored.asksForName
        scheduleEveryoneEnd()
        beamOverLog.info("Identity: storage unlocked")
        return true
    }

    /// Nil while there is no key (`DeviceKeyStore`): then this device is nobody, and neither advertises nor connects.
    var me: LocalDevice? {
        guard let key = DeviceKeyStore.current else { return nil }
        return LocalDevice(key: key, info: PeerInfo(version: BeamOverProtocol.shared.VERSION, id: key.id, name: name, platform: .ios,
                                                    networks: Interfaces.wifiNetworks(), caps: Self.caps, kind: Self.kind))
    }

    private func store(_ value: Any?, _ key: String) {
        if !locked { defaults.set(value, forKey: key) }
    }

    func rule(for key: String) -> DeviceRule? { knownDevices.rule(key: key) }

    /// `always` lets the next files of this device arrive without a question.
    func accepted(_ key: String, name: String, always: Bool) {
        knownDevices = knownDevices.accepted(key: key, name: name, always: always, nowMillis: Self.now)
    }

    func setRule(_ rule: DeviceRule, for key: String, name: String = "") {
        knownDevices = knownDevices.with(key: key, name: name, rule: rule, nowMillis: Self.now)
    }

    /// Keeps a known device's name current. For LocalSend only with a sender that proved to be the device.
    func seen(_ key: String, name: String) {
        let updated = knownDevices.seen(key: key, name: name, nowMillis: Self.now)
        if updated != knownDevices { knownDevices = updated }
    }

    /// Something we sent arrived there: from now on only this device counts as the one with its short key.
    func reached(_ peer: PeerInfo) {
        contacts = contacts.with(id: peer.id, name: peer.name, nowMillis: Self.now)
    }

    /// Whether we have never sent anything to this device: its user and ours may want to compare the code.
    func isNewContact(_ id: String) -> Bool { contacts.find(id: id) == nil }

    /// The user has neither decided about it nor sent anything to it.
    func isStranger(_ key: String) -> Bool { rule(for: key) == nil && isNewContact(key) }

    /// A device we don't know, under the name of one we do.
    func isNamesake(_ peer: PeerInfo) -> Bool { isNamesake(peer.id, name: peer.name) }
    func isNamesake(_ key: String, name: String) -> Bool { knownDevices.isNamesake(id: key, name: name, contacts: contacts) }

    func forget(_ key: String) {
        knownDevices = knownDevices.without(key: key)
        contacts = contacts.without(id: key)
    }

    var hasKnownDevices: Bool { !knownDevices.all.isEmpty || !contacts.all.isEmpty }

    func forgetAllDevices() {
        knownDevices = KnownDevices(all: [])
        contacts = Contacts(all: [])
        ShareSuggestions.forgetBeamOverDevices()
    }

    private func scheduleEveryoneEnd() {
        everyoneEnd?.cancel()
        let until = receiveRules.everyoneUntilMillis
        guard until != 0 else { return }
        let now = Self.now
        guard receiveRules.everyoneForNow(nowMillis: now) else {
            receiveRules = receiveRules.withAutoAccept(choice: receiveRules.autoAccept)
            return
        }
        everyoneEnd = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(until - now))
            guard !Task.isCancelled, let self, self.receiveRules.everyoneUntilMillis == until else { return }
            withMotion { self.receiveRules = self.receiveRules.withAutoAccept(choice: self.receiveRules.autoAccept) }
        }
    }

    func nameAsked() {
        asksForName = false
        store(true, "nameAsked")
    }

    var systemName: String { DeviceName.system }
    var name: String { customName ?? systemName }

    /// What this device can do for file routes. A Mac is `.ios` on the wire too.
    #if os(iOS)
    static var caps: Caps { BeamOverBridge.shared.caps(join: true, peerWifi: PeerWifi.available, moves: TestSwitches.routeContest) }
    #else
    /// Set by the Mac app; asked whenever the caps are read, so a refusal by macOS counts at once.
    nonisolated(unsafe) static var canJoin: () -> Bool = { false }
    static var caps: Caps { BeamOverBridge.shared.caps(join: canJoin(), peerWifi: PeerWifi.available, moves: TestSwitches.routeContest) }
    #endif

    static var kind: DeviceKind {
        #if os(macOS)
        .computer
        #else
        UIDevice.current.userInterfaceIdiom == .pad ? .tablet : .phone
        #endif
    }

    /// For the LocalSend layer, which reads it off the main actor.
    nonisolated static var storedIdKey: String? { PeerDirectory.shared.keyOf(id: DeviceKeyStore.current?.id) }

    /// What transfers taught about the routes to each peer (`PeerRoutes` by device id). Read from disk every time: app and
    /// share extension both write it.
    private var routeMemory: [String: String] {
        get { defaults.dictionary(forKey: "routeMemory") as? [String: String] ?? [:] }
        set { store(newValue, "routeMemory") }
    }

    func routes(to peerId: String) -> PeerRoutes {
        PeerRoutes.companion.decode(text: routeMemory[peerId])
    }

    /// Applies `change` (given the current epoch millis) and drops peers not met for months.
    func learn(_ peerId: String, _ change: (PeerRoutes, Int64) -> PeerRoutes) {
        guard !peerId.isEmpty else { return }
        let now = Self.now
        var memory = routeMemory.filter { !PeerRoutes.companion.decode(text: $0.value).isStale(now: now) }
        let routes = change(PeerRoutes.companion.decode(text: memory[peerId]), now)
        memory[peerId] = routes.encode()
        routeMemory = memory
        beamOverLog.info("Routes \(peerId, privacy: .public): \(routes.encode(), privacy: .public)")
    }

    nonisolated static var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
}

/// Unknown or missing values fall back to the core's defaults, never to more trust than that.
enum ReceiveRulesStore {
    static func decode(_ stored: [String: Any]?) -> ReceiveRules {
        let defaults = ReceiveRules(autoAccept: .trusted, unknownDevices: .ask, askAboveBytes: 0, everyoneUntilMillis: 0)
        guard let stored else { return defaults }
        let autoAccept = AutoAccept.entries.first { $0.name == stored["autoAccept"] as? String } ?? defaults.autoAccept
        let unknown = UnknownDevices.entries.first { $0.name == stored["unknownDevices"] as? String } ?? defaults.unknownDevices
        let above = (stored["askAboveBytes"] as? NSNumber)?.int64Value ?? 0
        let until = (stored["everyoneUntilMillis"] as? NSNumber)?.int64Value ?? 0
        return ReceiveRules(autoAccept: autoAccept, unknownDevices: unknown, askAboveBytes: max(0, above), everyoneUntilMillis: until)
    }

    static func encode(_ rules: ReceiveRules) -> [String: Any] {
        ["autoAccept": rules.autoAccept.name, "unknownDevices": rules.unknownDevices.name,
         "askAboveBytes": rules.askAboveBytes, "everyoneUntilMillis": rules.everyoneUntilMillis]
    }
}

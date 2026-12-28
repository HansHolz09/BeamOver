import CoreBluetooth
import BeamOverCore

var bluetoothBusy: String { String(localized: "Bluetooth is busy", comment: "Too much is queued on the Bluetooth connection") }

let beamOverService = CBUUID(string: BeamOverProtocol.shared.SERVICE_UUID)
let beamOverInfo = CBUUID(string: BeamOverProtocol.shared.INFO_UUID)
let beamOverInbox = CBUUID(string: BeamOverProtocol.shared.INBOX_UUID)
let beamOverOutbox = CBUUID(string: BeamOverProtocol.shared.OUTBOX_UUID)

/// One scanned address.
struct Sighting {
    var peripheral: CBPeripheral
    var lastSeen: Date
    /// Only Android devices send one; iOS peers are named by their INFO.
    var advert: AndroidAdvert?
}

@MainActor
@Observable
final class BleHub: NSObject {
    enum ScanDemand { case always, onDemand }

    var peers: [NearbyPeer] = []
    var state: CBManagerState = .unknown

    /// Nil as long as this device has no identity: then it neither advertises nor answers.
    @ObservationIgnored var me: () -> LocalDevice? = { nil }
    /// Nil in the share extension, which only sends.
    @ObservationIgnored var handler: InboundLink.Handler?
    @ObservationIgnored var nameProvider: () -> String = { "iPhone" }
    /// Background name lookups wait until this is over.
    @ObservationIgnored var isBusy: () -> Bool = { false }
    /// By bubble key: such a bubble must not be pruned.
    @ObservationIgnored var isSendingTo: (String) -> Bool = { _ in false }

    /// Nil until `powerOn`.
    @ObservationIgnored var peripheralManager: CBPeripheralManager!
    @ObservationIgnored private(set) var centralManager: CBCentralManager!
    @ObservationIgnored var outbox: CBMutableCharacteristic?
    @ObservationIgnored var serviceAdded = false
    @ObservationIgnored var seen: [UUID: Sighting] = [:]
    /// Where another device answered than the one its advert or INFO promised, and until when it is passed over.
    @ObservationIgnored var refused: [UUID: Date] = [:]
    /// By identity key.
    @ObservationIgnored var identities: [String: (name: String, platform: Platform?, kind: DeviceKind?)] = [:]
    @ObservationIgnored var links: [UUID: PeripheralLink] = [:]
    @ObservationIgnored var centralLinks: [UUID: CentralLink] = [:]
    @ObservationIgnored let notifyWaiters = Waiters()
    @ObservationIgnored private var pruneTimer: Timer?
    @ObservationIgnored var active = false
    @ObservationIgnored var names: PeerNames!

    /// Kept alive until the alert it triggered is answered.
    @ObservationIgnored var powerAlert: CBCentralManager?
    @ObservationIgnored private var scanDemand = ScanDemand.always
    @ObservationIgnored private var scanners = 0
    @ObservationIgnored var advertiseRetryAt = Date.distantPast
    @ObservationIgnored var scanHolds = 0

    /// Nil until it is published, and again after Bluetooth went off.
    @ObservationIgnored var channelPSM: CBL2CAPPSM?
    @ObservationIgnored var publishing = false
    @ObservationIgnored var publishFailed = false
    @ObservationIgnored let publishWaiters = Waiters()
    /// Oldest first.
    @ObservationIgnored var expectations: [ChannelExpectation] = []

    /// False in the share extension: no GATT service, no advertising.
    @ObservationIgnored let serves: Bool

    init(serves: Bool = true) {
        self.serves = serves
        super.init()
        names = PeerNames(hub: self)
        names.onResult = { [unowned self] in publish() }
    }

    /// Creating the managers makes iOS ask for access to Bluetooth, so this waits for the question for a name (`NameQuestion`).
    func powerOn() {
        guard centralManager == nil else { return }
        peripheralManager = CBPeripheralManager(delegate: self, queue: nil, options: nil)
        // With Bluetooth off, iOS offers its own alert with a shortcut to the Bluetooth settings.
        centralManager = CBCentralManager(delegate: self, queue: nil, options: [CBCentralManagerOptionShowPowerAlertKey: true])
    }

    /// iOS shows its "Bluetooth is off" alert only when a central manager is created.
    func showPowerAlert() {
        guard state == .poweredOff else { return }
        powerAlert = CBCentralManager(delegate: nil, queue: nil, options: [CBCentralManagerOptionShowPowerAlertKey: true])
    }

    /// `.onDemand`: scans only between `beginScanning` and `endScanning` (the Mac app, which runs all day).
    func activate(scanning: ScanDemand = .always) {
        powerOn()
        if TestSwitches.noBluetooth {
            beamOverLog.info("Bluetooth off for tests (-noBle)")
            return
        }
        active = true
        scanDemand = scanning
        startAdvertising()
        startScanning()
        schedulePrune()
    }

    /// Slow on a Mac nobody searches with, where only the watchdog is left to do.
    private var pruneInterval: Double {
        let healthy = !serves || peripheralManager.state != .poweredOn || peripheralManager.isAdvertising
        return healthy && !wantsScan && seen.isEmpty && links.isEmpty ? 10 : 1.5
    }

    func schedulePrune() {
        guard active else { return }
        let interval = pruneInterval
        guard pruneTimer?.timeInterval != interval else { return }
        pruneTimer?.invalidate()
        let timer = Timer.scheduledTimer(withTimeInterval: interval, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.prune() }
        }
        timer.tolerance = interval / 5
        pruneTimer = timer
    }

    /// Pair with `endScanning`. Only counts with `.onDemand`.
    func beginScanning() {
        scanners += 1
        startScanning()
        schedulePrune()
    }

    func endScanning() {
        scanners = max(0, scanners - 1)
        if !wantsScan, centralManager?.isScanning == true { centralManager.stopScan() }
    }

    var wantsScan: Bool { active && (scanDemand == .always || scanners > 0) }

    func deactivate() {
        active = false
        pruneTimer?.invalidate(); pruneTimer = nil
        if centralManager?.isScanning == true { centralManager.stopScan() }
        if peripheralManager?.isAdvertising == true { peripheralManager.stopAdvertising() }
        seen.removeAll(); publish()
    }

    /// iOS can stop advertising or scanning on its own, e.g. after a Bluetooth reset, and nothing else would restart it.
    private func heal() {
        guard active else { return }
        if peripheralManager.state == .poweredOn {
            if serves, !serviceAdded { setUpService() }
            if serviceAdded, !peripheralManager.isAdvertising, Date() >= advertiseRetryAt { startAdvertising() }
        }
        if centralManager.state == .poweredOn, wantsScan, scanHolds == 0, !centralManager.isScanning {
            beamOverLog.info("scan was not running, restarting")
            startScanning()
        }
    }

    private func prune() {
        defer { schedulePrune() }
        heal()
        pruneIdleLinks()
        guard scanHolds == 0 else { return } // no scan results while held: keep the list
        let limit = Date().addingTimeInterval(-9)
        let before = seen.count
        // A peer whose address rotated during a send keeps its old sighting until the send ends.
        seen = seen.filter { $0.value.lastSeen > limit || (peer($0.key, $0.value).map { isSendingTo($0.id) } ?? false) }
        if seen.count != before { publish() }
    }
}

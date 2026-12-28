import CoreBluetooth
import BeamOverCore

var bluetoothOffMessage: String { String(localized: "Bluetooth is off") }
var bluetoothChannelUnavailable: String { String(localized: "Bluetooth channel not available") }
var deviceNotResponding: String { String(localized: "The device isn't responding") }

/// Outgoing connection to a peer's GATT server: carries the frames of a control connection, or only reads INFO.
@MainActor
final class CentralLink: NSObject, ClientTransport {
    let peripheral: CBPeripheral
    private weak var hub: BleHub?
    private var inbox: CBCharacteristic?
    private let assembler = AppleFrameAssembler()

    private var operation: CheckedContinuation<Any?, Error>?
    private var operationTimer: Task<Void, Never>?
    private var operationToken = 0
    private let writeReady = Waiters()

    private weak var link: ControlLink?
    private(set) var isDisconnected = false
    /// Thrown by every later call.
    private var disconnectError: Error?
    /// 0 until `connect(for:)` returned.
    private var infoReadMs: Int64 = 0

    /// For the planner's first guess at the throughput. iOS reveals neither PHY nor connection interval: the MTU and the timing of the INFO
    /// read have to do.
    var quality: BleLink {
        BleLink(mtu: Int32(peripheral.maximumWriteValueLength(for: .withoutResponse) + 3), phy2M: nil, infoReadMs: infoReadMs)
    }

    init(peripheral: CBPeripheral, hub: BleHub) {
        self.peripheral = peripheral
        self.hub = hub
        super.init()
    }

    func connect(for link: ControlLink) async throws {
        self.link = link
        // What INFO says doesn't count here, only how long it takes.
        _ = try await connect(subscribe: true, connectTimeout: 10, stepTimeout: 6)
    }

    /// For the name lookup; the caller closes the link afterwards.
    func readInfo() async throws -> PublicInfo {
        try await connect(subscribe: false, connectTimeout: 5, stepTimeout: 3)
    }

    private func connect(subscribe: Bool, connectTimeout: Double, stepTimeout: Double) async throws -> PublicInfo {
        guard let hub, hub.centralManager.state == .poweredOn else { throw BeamOverError(bluetoothOffMessage) }
        try Task.checkCancellation()
        hub.register(self, for: peripheral)
        peripheral.delegate = self
        isDisconnected = false
        disconnectError = nil
        do {
            _ = try await perform(timeout: connectTimeout) { hub.centralManager.connect(self.peripheral, options: nil) }
            _ = try await perform(timeout: stepTimeout) { self.peripheral.discoverServices([beamOverService]) }
            guard let service = peripheral.services?.first(where: { $0.uuid == beamOverService }) else {
                throw BeamOverError(String(localized: "BeamOver isn't running on the device"))
            }
            _ = try await perform(timeout: stepTimeout) { self.peripheral.discoverCharacteristics([beamOverInfo, beamOverInbox, beamOverOutbox], for: service) }
            let characteristics = service.characteristics ?? []
            guard let info = characteristics.first(where: { $0.uuid == beamOverInfo }),
                  let inbox = characteristics.first(where: { $0.uuid == beamOverInbox }),
                  let outbox = characteristics.first(where: { $0.uuid == beamOverOutbox }) else {
                throw BeamOverError(String(localized: "Unknown BeamOver version"))
            }
            self.inbox = inbox
            let readAt = Date()
            let raw = try await perform(timeout: stepTimeout) { self.peripheral.readValue(for: info) } as? Data
            // One request, one response: about two connection intervals. A long INFO takes more round trips and says nothing.
            let fits = (raw?.count ?? .max) < peripheral.maximumWriteValueLength(for: .withoutResponse)
            infoReadMs = fits ? Int64(Date().timeIntervalSince(readAt) * 1000) : 0
            guard let raw, let publicInfo = BeamOverBridge.shared.parseInfo(data: raw) else { throw BeamOverError(String(localized: "The device isn't responding correctly")) }
            if subscribe {
                _ = try await perform(timeout: stepTimeout) { self.peripheral.setNotifyValue(true, for: outbox) }
            }
            return publicInfo
        } catch {
            close()
            throw error
        }
    }

    func close() {
        operationTimer?.cancel()
        hub?.centralManager.cancelPeripheralConnection(peripheral)
        hub?.unregister(self)
        markDisconnected(nil)
    }

    /// The channel lives only as long as the link stays open.
    func openChannel(psm: Int32, timeout: Double) async throws -> CBL2CAPChannel {
        guard let psm = CBL2CAPPSM(exactly: psm) else { throw BeamOverError(.invalidChannel) }
        let opened = try await perform(timeout: timeout) { self.peripheral.openL2CAPChannel(psm) }
        guard let channel = opened as? CBL2CAPChannel else { throw BeamOverError(bluetoothChannelUnavailable) }
        return channel
    }

    func ready(cancellable: Bool, until deadline: Date) async throws {
        while true {
            if cancellable { try Task.checkCancellation() }
            if inbox == nil || isDisconnected { throw disconnected }
            if peripheral.canSendWriteWithoutResponse { return }
            let left = deadline.timeIntervalSinceNow
            guard left > 0 else { throw BeamOverError(deviceNotResponding) }
            await writeReady.wait(timeout: left, cancellable: cancellable)
        }
    }

    func write(_ frame: Data, until deadline: Date) async throws {
        do {
            guard let inbox else { throw disconnected }
            let size = max(20, peripheral.maximumWriteValueLength(for: .withoutResponse))
            for chunk in try BeamOverBridge.shared.chunks(frame: frame, maxChunk: Int32(size)) {
                try await ready(cancellable: false, until: min(deadline, Date().addingTimeInterval(5)))
                peripheral.writeValue(chunk, for: inbox, type: .withoutResponse)
            }
        } catch {
            close()
            throw error
        }
    }

    private func perform(timeout: Double, _ start: () -> Void) async throws -> Any? {
        try Task.checkCancellation()
        // A disconnected peripheral never calls back.
        if isDisconnected { throw disconnected }
        operationToken += 1
        let token = operationToken
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                operation = continuation
                start()
                operationTimer?.cancel()
                operationTimer = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(timeout))
                    guard !Task.isCancelled else { return }
                    self?.failOperation(BeamOverError(deviceNotResponding))
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                guard let self, self.operationToken == token else { return }
                self.failOperation(CancellationError())
            }
        }
    }

    private func finishOperation(_ value: Any?) {
        operationTimer?.cancel()
        let pending = operation
        operation = nil
        pending?.resume(returning: value)
    }

    private func failOperation(_ error: Error) {
        operationTimer?.cancel()
        let pending = operation
        operation = nil
        pending?.resume(throwing: error)
    }

    func didConnect() { finishOperation(nil) }

    func didDisconnect(_ error: Error?) { markDisconnected(error) }

    private var disconnected: Error { disconnectError ?? BeamOverError(String(localized: "Bluetooth connection lost")) }

    private func markDisconnected(_ error: Error?) {
        guard !isDisconnected else { return }
        isDisconnected = true
        disconnectError = error
        failOperation(disconnected)
        writeReady.wakeAll()
        link?.lost(disconnected)
    }
}

extension CentralLink: @preconcurrency CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error { failOperation(error) } else { finishOperation(nil) }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        if let error { failOperation(error) } else { finishOperation(nil) }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if characteristic.uuid == beamOverInfo {
            if let error { failOperation(error) } else { finishOperation(characteristic.value) }
        } else if characteristic.uuid == beamOverOutbox, let value = characteristic.value {
            guard let link else { return }
            if let frame = assembler.feed(chunk: value, maxFrame: link.maxFrame) { link.received(frame) }
            if assembler.refused { link.close() }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        if let error { failOperation(error) } else { finishOperation(nil) }
    }

    func peripheral(_ peripheral: CBPeripheral, didOpen channel: CBL2CAPChannel?, error: Error?) {
        if let channel { finishOperation(channel) } else { failOperation(error ?? BeamOverError(bluetoothChannelUnavailable)) }
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        writeReady.wakeAll()
    }
}

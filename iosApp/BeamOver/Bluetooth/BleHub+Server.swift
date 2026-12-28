import CoreBluetooth
import BeamOverCore

extension BleHub {
    func refreshAdvertisement() {
        guard peripheralManager?.isAdvertising == true else { return }
        peripheralManager.stopAdvertising()
        startAdvertising()
    }

    func setUpService() {
        guard serves, !TestSwitches.noBluetooth, !serviceAdded, peripheralManager.state == .poweredOn else { return }
        let info = CBMutableCharacteristic(type: beamOverInfo, properties: [.read], value: nil, permissions: [.readable])
        let inbox = CBMutableCharacteristic(type: beamOverInbox, properties: [.write, .writeWithoutResponse], value: nil, permissions: [.writeable])
        let outbox = CBMutableCharacteristic(type: beamOverOutbox, properties: [.notify], value: nil, permissions: [.readable])
        let service = CBMutableService(type: beamOverService, primary: true)
        service.characteristics = [info, inbox, outbox]
        self.outbox = outbox
        // A leftover service after a power cycle would hold the outbox centrals subscribe to, while notifications go to the new one.
        peripheralManager.removeAllServices()
        peripheralManager.add(service)
        serviceAdded = true
    }

    func startAdvertising() {
        guard active, serviceAdded, peripheralManager.state == .poweredOn, !peripheralManager.isAdvertising, me() != nil else { return }
        peripheralManager.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [beamOverService],
            // iOS puts the name into the scan response, truncated to the space left.
            CBAdvertisementDataLocalNameKey: nameProvider(),
        ])
    }

    /// Goes on in a cancelled task: the peer could not read on after half a frame.
    func notify(_ chunk: Data, via link: PeripheralLink, until deadline: Date) async throws {
        while true {
            guard let outbox, peripheralManager.state == .poweredOn, !link.closed else { throw BeamOverError(String(localized: "Disconnected")) }
            if peripheralManager.updateValue(chunk, for: outbox, onSubscribedCentrals: [link.central]) { return }
            let left = deadline.timeIntervalSinceNow
            guard left > 0 else { throw BeamOverError(bluetoothBusy) }
            // Transmit queue full: wait for peripheralManagerIsReady(toUpdateSubscribers:).
            await notifyWaiters.wait(timeout: min(left, 2), cancellable: false)
        }
    }

    func wakeSenders() { notifyWaiters.wakeAll() }

    private func startLink(on transport: PeripheralLink) -> InboundLink? {
        guard let me = me(), let handler else { return nil }
        return InboundLink(transport, source: transport.central.identifier.uuidString, me: me, handler: handler)
    }

    /// Published on first use and then kept: a channel without the key of a session is dropped anyway.
    func channel(timeout: Double = 5) async throws -> CBL2CAPPSM {
        let deadline = Date().addingTimeInterval(timeout)
        publishFailed = false
        while true {
            if let channelPSM { return channelPSM }
            try Task.checkCancellation()
            guard peripheralManager.state == .poweredOn else { throw BeamOverError(bluetoothOffMessage) }
            let left = deadline.timeIntervalSinceNow
            guard !publishFailed, left > 0 else { throw BeamOverError(bluetoothChannelUnavailable) }
            if !publishing {
                publishing = true
                peripheralManager.publishL2CAPChannel(withEncryption: false)
            }
            await publishWaiters.wait(timeout: left)
        }
    }

    /// Call before the sender learns the PSM, and `forget` it when the receive is over.
    func expectChannel(from central: CBCentral) -> ChannelExpectation {
        let expectation = ChannelExpectation(central: central.identifier)
        expectations.append(expectation)
        return expectation
    }

    func forget(_ expectation: ChannelExpectation) {
        expectations.removeAll { $0 === expectation }
    }

    /// Short connection intervals while `central` sends us files. Only a wish: the central decides.
    func hurry(_ central: CBCentral, _ on: Bool) {
        guard peripheralManager.state == .poweredOn else { return }
        peripheralManager.setDesiredConnectionLatency(on ? .low : .medium, for: central)
    }
}

extension BleHub: @preconcurrency CBPeripheralManagerDelegate {
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        state = peripheral.state
        if peripheral.state == .poweredOn {
            setUpService()
        } else {
            serviceAdded = false
            let closing = Array(links.values)
            links.removeAll()
            closing.forEach { $0.close() }
            notifyWaiters.wakeAll()
            // The published channel is gone with the stack.
            channelPSM = nil
            publishing = false
            publishWaiters.wakeAll()
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didPublishL2CAPChannel PSM: CBL2CAPPSM, error: Error?) {
        publishing = false
        if let error {
            beamOverLog.error("publishing the L2CAP channel failed: \(error.localizedDescription, privacy: .public)")
            publishFailed = true
        } else {
            beamOverLog.info("L2CAP channel published, psm \(PSM)")
            channelPSM = PSM
        }
        publishWaiters.wakeAll()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard let channel else {
            beamOverLog.error("incoming L2CAP channel failed: \(error?.localizedDescription ?? "?", privacy: .public)")
            return
        }
        // If the identifiers do not line up, the oldest waiting receive checks the key.
        let address = channel.peer.identifier
        guard let expectation = expectations.first(where: { $0.central == address }) ?? expectations.first else {
            beamOverLog.error("L2CAP channel from \(address, privacy: .public) without a waiting receive, dropped")
            return // releasing the channel closes it
        }
        expectation.offer(channel)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            beamOverLog.error("adding the GATT service failed: \(error.localizedDescription, privacy: .public)")
            serviceAdded = false
            return
        }
        startAdvertising()
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        guard let error else { return }
        beamOverLog.error("advertising failed: \(error.localizedDescription, privacy: .public)")
        advertiseRetryAt = Date().addingTimeInterval(3)
        schedulePrune()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard request.characteristic.uuid == beamOverInfo else {
            peripheral.respond(to: request, withResult: .readNotPermitted); return
        }
        let link = link(for: request.central)
        if request.offset == 0 || link.infoSnapshot == nil {
            link.infoSnapshot = me().map { BeamOverBridge.shared.infoData(info: $0.info) }
        }
        let value = link.infoSnapshot ?? Data()
        guard request.offset <= value.count else {
            peripheral.respond(to: request, withResult: .invalidOffset); return
        }
        request.value = value.subdata(in: request.offset..<value.count)
        peripheral.respond(to: request, withResult: .success)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests where request.characteristic.uuid == beamOverInbox {
            guard let value = request.value else { continue }
            let link = link(for: request.central)
            link.received(value) { startLink(on: link) }
        }
        if let first = requests.first { peripheral.respond(to: first, withResult: .success) }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        let link = link(for: central)
        link.didSubscribe()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        links.removeValue(forKey: central.identifier)?.close()
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        notifyWaiters.wakeAll()
    }

    /// Centrals that only read INFO never subscribe, and CoreBluetooth reports no disconnect to a peripheral: their links would pile up.
    func pruneIdleLinks() {
        let limit = Date().addingTimeInterval(-30)
        for (id, link) in links where !link.subscribed && link.lastActivity < limit {
            links[id] = nil
            link.close()
        }
    }

    func link(for central: CBCentral) -> PeripheralLink {
        if let existing = links[central.identifier] { existing.lastActivity = Date(); return existing }
        let link = PeripheralLink(central: central, hub: self)
        // didSubscribe fires only once per connection; pick up an existing subscription.
        if outbox?.subscribedCentrals?.contains(where: { $0.identifier == central.identifier }) == true { link.didSubscribe() }
        links[central.identifier] = link
        return link
    }
}

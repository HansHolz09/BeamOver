import SwiftUI

extension LocalSendModel {
    /// Without devices that are listed as BeamOver peers, which have better routes.
    func devices(besides beamOverPeers: [NearbyPeer]) -> [LocalSendDevice] {
        LocalSendDevice.visible(devices, besides: beamOverPeers)
    }

    func isSending(to device: LocalSendDevice) -> Bool { sends[device.id] != nil && outgoing[device.id]?.isFinished == false }

    func cancel(_ device: LocalSendDevice) {
        guard let send = sends[device.id] else { return }
        localSendLog.info("Send to \(device.name, privacy: .public) cancelled by user")
        send.task?.cancel()
        if outgoing[device.id]?.isFinished == false {
            outgoing[device.id] = TransferState(phase: .failed, detail: L10n.cancelled)
        }
    }

    /// One text file whose content travels in the offer itself.
    func sendText(to device: LocalSendDevice, text: String) {
        send(to: device, files: [], text: text)
    }

    func sendFiles(to device: LocalSendDevice, files: [OutgoingFile]) {
        send(to: device, files: files, text: nil)
    }

    func send(to device: LocalSendDevice, files: [OutgoingFile], text: String?) {
        let key = device.id
        // A cancelled send still tells the receiver: the new one shows at once and starts after it.
        let last = sends[key]
        guard last?.task?.isCancelled != false else { return }
        outgoing[key] = last == nil ? nil : TransferState(phase: .connecting, detail: L10n.connecting)
        let send = LocalSendOutgoing()
        sends[key] = send
        transfersChanged()
        let update: (TransferState) -> Void = { [weak self] state in
            guard let self, self.sends[key] === send, self.outgoing[key]?.isFinished != true || state.isFinished else { return }
            self.outgoing[key] = state
            self.reportProgress()
        }
        send.task = Task {
            var succeeded = false
            await last?.task?.value
            do {
                try Task.checkCancellation() // cancelled while it waited for the last one
                try await transfer(to: device, files: files, text: text, send: send, update: update)
                guard sends[key] === send else { return }
                succeeded = true
                Feedback.notify(.success)
                if let state = outgoing[key] { Spoken.announce(device: device.name, result: state.detail) }
                ShareSuggestions.donate(.localSend(fingerprint: device.fingerprint), name: device.name)
            } catch {
                guard sends[key] === send else { return }
                let cancelled = LocalSendOutgoing.isOwnCancel(error)
                if !cancelled { localSendLog.error("Send to \(device.name, privacy: .public) failed: \(error.localizedDescription, privacy: .public)") }
                if outgoing[key]?.isFinished != true {
                    let detail = cancelled ? L10n.cancelled : LocalSendOutgoing.describe(error, name: device.name)
                    outgoing[key] = TransferState(phase: .failed, detail: detail)
                    if !cancelled {
                        Feedback.notify(.error)
                        Spoken.announce(device: device.name, result: detail)
                    }
                }
            }
            sends[key] = nil
            transfersChanged(succeeded: succeeded)
            let result = outgoing[key]
            // In a task of its own: this one may be cancelled, and then it doesn't wait.
            Task {
                await timeToRead(4)
                if sends[key] == nil, let result, result.isFinished, outgoing[key] == result { outgoing[key] = nil }
            }
        }
    }

    func transfer(to device: LocalSendDevice, files: [OutgoingFile], text: String?, send: LocalSendOutgoing,
                          update: @escaping (TransferState) -> Void) async throws {
        update(TransferState(phase: .connecting, detail: files.contains(where: \.isLoading) ? L10n.preparing : L10n.connecting))
        // Everything is open and checked before the receiver is asked.
        let files = try await OpenedFile.open(files)
        hold?.continueInBackground(title: L10n.sending, subtitle: device.name, bytes: files.reduce(0) { $0 + $1.size })
        update(TransferState(phase: .connecting, detail: L10n.connecting))
        guard let context = await hub.sendContext(for: device.fingerprint) else { throw BeamOverError(String(localized: "\(device.name) is no longer reachable", comment: "%@ is a device name")) }
        let detail = try await send.run(
            to: context.peer, name: device.name, identity: context.identity, local: context.local, hasServer: context.hasServer,
            files: files, text: text, decisionWait: Self.decisionWait,
            askPin: { [pinQuestion] retry in await pinQuestion.ask(device.name, retry: retry) },
            step: { step in
                switch step {
                case .waiting: update(TransferState(phase: .waiting, detail: L10n.waiting(for: device.name)))
                case .pinRequired: update(TransferState(phase: .waiting, detail: L10n.pinRequired))
                case .uploading(let done, let total): update(.moving(done, total, confirming: L10n.waitingForConfirmation))
                }
            },
            bestEffort: { work in BackgroundTask.bestEffort("beamover.localsend.cancel", seconds: 3, work) })
        update(TransferState(phase: .done, detail: detail))
    }
}

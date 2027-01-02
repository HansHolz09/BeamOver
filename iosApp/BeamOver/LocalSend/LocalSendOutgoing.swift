import Foundation
import BeamOverCore

/// One send to a LocalSend device, as the app and the share extension both run it. The caller owns the task.
@MainActor
final class LocalSendOutgoing {
    enum Step {
        case waiting
        case pinRequired
        /// Of all accepted files.
        case uploading(done: Int64, total: Int64)
    }

    var task: Task<Void, Never>?
    /// The app's server matches a receiver's cancel request against these.
    private(set) var address = ""
    private(set) var sessionId: String?
    /// No cancel notice is due.
    var receiverEnded = false

    /// Returns the line to show when it went through, and throws one otherwise, also if only some files arrived. `askPin` returns nil to cancel.
    /// `bestEffort` runs the cancel notice outside the (possibly cancelled) send task. `hasServer`: this process hears a cancel at the port
    /// in `local`.
    func run(to peer: LocalSendPeer, name: String, identity: LocalSendIdentity, local: DeviceInfo, hasServer: Bool,
             files: [OpenedFile], text: String?, decisionWait: Double,
             askPin: @escaping (_ retry: Bool) async -> String?,
             step: @escaping (Step) -> Void,
             bestEffort: (@escaping @MainActor () async -> Void) async -> Void) async throws -> String {
        address = peer.address
        let cancels = hasServer || files.isEmpty ? nil : await LocalSendCancelListener.start(identity: identity, from: peer.address) { [weak self] id in
            Task { @MainActor in self?.receiverCancelled(id) }
        }
        defer { cancels?.close() }
        let local = cancels.map { local.listening(on: $0.port) } ?? local
        let sender = LocalSendSender.shared
        let bridge = LocalSendBridge.shared
        // A receiver may want a short text as a file too, and LocalSend 1.19 always wants a longer one that way.
        var items: [(dto: FileDto, source: LocalSendUpload)] = files.map {
            (FileDto(id: UUID().uuidString.lowercased(), fileName: $0.name, size: $0.size, fileType: $0.mime ?? LocalSendFiles.shared.DEFAULT_MIME,
                     modifiedMillis: KotlinLong(value: $0.modified)), .file($0))
        }
        let offer: KotlinByteArray
        if let text {
            let id = UUID().uuidString.lowercased()
            let bytes = Data(text.utf8)
            items = [(FileDto(id: id, fileName: "\(id).txt", size: Int64(bytes.count), fileType: LocalSendFiles.shared.TEXT_MIME, modifiedMillis: nil), .text(bytes))]
            offer = sender.textOffer(local: local, text: text, fileId: id)
        } else {
            offer = sender.fileOffer(local: local, files: items.map(\.dto))
        }
        // The certificate the peer was found with.
        let pinned = peer.https ? peer.fingerprint : nil
        let maxResponse = Int(sender.maxPrepareResponseBytes(files: Int32(items.count)))
        let exchange: (Data, Double, Int, ((LocalSendStream) async throws -> Void)?) async throws -> LocalSendResponse = { request, wait, attempts, body in
            try await LocalSendClient.exchange(address: peer.address, port: peer.port, https: peer.https, identity: identity, pinned: pinned,
                                               request: request, connectTimeout: 3, responseTimeout: wait, connectAttempts: attempts, maxResponse: maxResponse, body: body)
        }

        let nothingAccepted = BeamOverError(String(localized: "\(name) didn't accept any file", comment: "%@ is a device name"))
        var pin: String?
        var outcome: PrepareOutcome
        let offered = localSendNow()
        while true {
            step(.waiting)
            let out = Flag()
            let response: LocalSendResponse
            do {
                response = try await exchange(bridge.data(bytes: sender.prepareUploadRequest(peer: peer, body: offer, pin: pin)), decisionWait, 1) { _ in out.set() }
            } catch {
                // LocalSend up to 1.17 does not notice the closed connection, goes on asking its user and turns every other sender away.
                if out.isSet {
                    let withdraw = bridge.data(bytes: sender.cancelOfferRequest(peer: peer))
                    await bestEffort { _ = try? await exchange(withdraw, 2, 1, nil) }
                }
                throw error
            }
            outcome = sender.prepareOutcome(status: Int32(response.status), body: bridge.bytes(data: response.body))
            localSendLog.info("Send to \(name, privacy: .public): prepare-upload \(outcome.status) \(outcome.kind.name, privacy: .public) after \(localSendNow() - offered) ms")
            guard outcome.kind == .pinRequired else { break }
            step(.pinRequired)
            guard let entered = await askPin(pin != nil) else { throw CancellationError() }
            pin = entered
        }
        switch outcome.kind {
        case .accepted:
            break
        case .noUploadNeeded:
            if let text, LocalSendFiles.shared.isInlineText(text: text) { return L10n.sent }
            throw nothingAccepted
        case .rejected:
            throw BeamOverError(.declined)
        case .busy:
            throw BeamOverError(String(localized: "\(name) is receiving something else right now", comment: "%@ is a device name"))
        case .tooManyAttempts:
            throw BeamOverError(String(localized: "Too many wrong PINs, try again later"))
        case .noSpace:
            throw BeamOverError(.noSpace)
        default:
            if let message = outcome.message { localSendLog.error("Send to \(name, privacy: .public): \(message.prefix(200))") }
            throw BeamOverError(String(localized: "Sending failed (\(Int(outcome.status)))", comment: "%lld is an HTTP status code"))
        }

        let sessionId = outcome.sessionId
        self.sessionId = sessionId
        var saved = 0
        var failed: [String] = []
        var diskFull = 0
        do {
            let accepted = items.filter { outcome.tokens[$0.dto.id] != nil }
            guard !accepted.isEmpty else { throw nothingAccepted }
            let total = accepted.reduce(Int64(0)) { $0 + $1.dto.size }
            var done: Int64 = 0
            var sent: [String: Int64] = [:]
            step(.uploading(done: 0, total: total))
            let uploadStarted = localSendNow()
            /// Reports of parallel uploads may overtake each other.
            func progressed(_ id: String, _ bytes: Int64) {
                let before = sent[id] ?? 0
                guard bytes > before else { return }
                sent[id] = bytes
                done += bytes - before
                step(.uploading(done: done, total: total))
            }
            func upload(_ dto: FileDto, _ source: LocalSendUpload) async throws {
                guard let token = outcome.tokens[dto.id] else { return }
                let head = bridge.data(bytes: sender.uploadRequestHead(peer: peer, sessionId: sessionId, fileId: dto.id, token: token,
                                                                         contentType: dto.fileType, contentLength: dto.size))
                defer { source.finished() }
                let id = dto.id
                let progress: @Sendable (Int64) -> Void = { bytes in Task { @MainActor in progressed(id, bytes) } }
                var attempts = 0
                while true {
                    attempts += 1
                    // Read first, then connect: the head never goes out without the bytes that follow it.
                    let start = try await offMain { try source.read(at: 0) }
                    let response: LocalSendResponse
                    do {
                        response = try await exchange(head + start, 60, 3) { stream in try await source.writeRest(to: stream, from: Int64(start.count), progress: progress) }
                    } catch {
                        if !(error is CancellationError) {
                            localSendLog.error("Send \(sessionId, privacy: .public): upload of \(dto.fileName, privacy: .public) (\(dto.size) bytes) failed: \(String(describing: error), privacy: .public)")
                        }
                        throw error
                    }
                    switch sender.uploadOutcome(status: Int32(response.status)) {
                    case .saved:
                        saved += 1
                        return progressed(id, dto.size)
                    case .checksumMismatch where attempts < Int(LocalSendReceiver.companion.MAX_UPLOAD_ATTEMPTS):
                        localSendLog.error("Send \(sessionId, privacy: .public): checksum mismatch for \(dto.fileName, privacy: .public), retrying")
                    case .refused:
                        receiverEnded = true
                        throw BeamOverError(.cancelledByReceiver)
                    default:
                        // Only this file is lost, as with LocalSend's own sender: the others go on.
                        localSendLog.error("Send \(sessionId, privacy: .public): the receiver could not save \(dto.fileName, privacy: .public) (status \(response.status))")
                        failed.append(dto.fileName)
                        // Insufficient Storage, said twice: no more gigabytes for nothing.
                        if response.status == 507 { diskFull += 1 }
                        if diskFull > 1 { throw BeamOverError(.noSpace) }
                        return progressed(id, dto.size)
                    }
                }
            }
            // Setting up a connection takes longer than a small file's bytes: a few side by side. A large file fills the link alone.
            var waiting = accepted.filter { $0.dto.size <= Self.smallUpload }[...]
            try await withThrowingTaskGroup(of: Void.self) { group in
                for running in 0... {
                    if running >= Self.parallelUploads { _ = try await group.next() }
                    guard let (dto, source) = waiting.popFirst() else { break }
                    group.addTask { @MainActor in try await upload(dto, source) }
                }
                try await group.waitForAll()
            }
            for (dto, source) in accepted where dto.size > Self.smallUpload { try await upload(dto, source) }
            let millis = max(1, localSendNow() - uploadStarted)
            localSendLog.info("Send to \(name, privacy: .public): \(total) bytes in \(millis) ms (\(String(format: "%.1f", Double(total) / Double(millis) / 1000), privacy: .public) MB/s)")
            if failed.isEmpty {
                // The receiver's user may have chosen only some of the files.
                return saved < items.count ? L10n.sent(files: saved, of: items.count) : L10n.sent(files: saved)
            }
        } catch {
            // Of parallel uploads, one may see its connection break before another gets the answer.
            if receiverEnded { throw BeamOverError(.cancelledByReceiver) }
            let request = bridge.data(bytes: sender.cancelRequest(peer: peer, sessionId: sessionId))
            await bestEffort { _ = try? await exchange(request, 2, 1, nil) }
            throw error
        }
        // Every file is settled, which ends the session at the receiver: no cancel notice.
        throw BeamOverError(saved > 0 ? L10n.sent(files: saved, of: items.count)
                       : String(localized: "\(name) couldn't save \(failed[0])", comment: "%1$@ is a device name, %2$@ a file name"))
    }

    /// LocalSend drops connections beyond 8 per device, and discovery needs some too.
    private static let smallUpload: Int64 = 4 << 20
    private static let parallelUploads = 3

    private func receiverCancelled(_ id: String) {
        guard id == sessionId, !receiverEnded else { return }
        localSendLog.info("Send \(id, privacy: .public) cancelled by the receiver")
        receiverEnded = true
        task?.cancel()
    }

    /// Ended by the user, or by the system on this side.
    static func isOwnCancel(_ error: Error) -> Bool {
        error.failureCode != .cancelledByReceiver && (error is CancellationError || Task.isCancelled)
    }

    static func describe(_ error: Error, name: String) -> String {
        if error is BeamOverError || error is LocalNetworkDenied { return error.localizedDescription }
        return String(localized: "Connection to \(name) failed", comment: "%@ is a device name")
    }
}

private final class Flag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    var isSet: Bool { lock.withLock { value } }
    func set() { lock.withLock { value = true } }
}

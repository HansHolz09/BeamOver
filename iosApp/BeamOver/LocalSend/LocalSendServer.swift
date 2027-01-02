import Foundation
import Network
import CryptoKit
import BeamOverCore

/// BeamOver's LocalSend HTTPS server, which routes requests into the hub.
final class LocalSendServer: @unchecked Sendable {
    let port: Int32
    private let listener: NWListener
    private let lock = NSLock()
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    /// Guarded by `lock`.
    private let limiter = ConnectionLimiter()
    private var closed = false
    /// The real names of the outermost folders a session has sent.
    private var folders: (sessionId: String, names: [String: String]) = ("", [:])

    private static let requestIdle: Double = 30
    /// For all of a JSON body: a client that sends a byte now and then would keep the only place for large ones.
    private static let jsonTime: Double = 60
    /// How long the body of a refused request is still read and dropped.
    private static let drainTime: Double = 1

    private init(listener: NWListener, port: Int32) {
        self.listener = listener
        self.port = port
    }

    /// On LocalSend's port, or on a free one if that is taken; peers' subnet scans only look at the former.
    static func start(identity: LocalSendIdentity, hub: LocalSendHub, onFailure: @escaping @Sendable () -> Void) async throws -> LocalSendServer {
        // Often busy for a moment only: on a Mac, BeamOver takes over right when the official app quits, before its sockets are closed.
        var attempt = 0
        while true {
            do {
                return try await start(identity: identity, port: NWEndpoint.Port(rawValue: UInt16(LocalSend.shared.DEFAULT_PORT)), hub: hub, onFailure: onFailure)
            } catch {
                attempt += 1
                if attempt < Self.defaultPortAttempts, !Task.isCancelled {
                    try? await Task.sleep(for: .milliseconds(250))
                    continue
                }
                localSendLog.notice("Port \(LocalSend.shared.DEFAULT_PORT) unavailable (\(String(describing: error), privacy: .public)), using another")
                return try await start(identity: identity, port: nil, hub: hub, onFailure: onFailure)
            }
        }
    }

    private static let defaultPortAttempts = 8

    private static func start(identity: LocalSendIdentity, port: NWEndpoint.Port?, hub: LocalSendHub,
                              onFailure: @escaping @Sendable () -> Void) async throws -> LocalSendServer {
        let parameters = LocalSendNet.parameters(tls: LocalSendTLS.server(identity))
        // One device can have any number of IPv6 addresses, and the limits count by address. LocalSend itself only uses IPv4.
        (parameters.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
        let listener = try port.map { try NWListener(using: parameters, on: $0) } ?? NWListener(using: parameters)
        let pending = Pending<Void>()
        // Accepted connections wait here until the server object exists.
        let (accepted, sink) = AsyncStream.makeStream(of: NWConnection.self)
        listener.newConnectionHandler = { sink.yield($0) }
        listener.stateUpdateHandler = { state in
            switch state {
            case .ready:
                pending.finish(.success(()))
            case .failed(let error), .waiting(let error):
                // After ready, the socket is gone (iOS reclaims listeners of suspended apps).
                if !pending.finish(.failure(error)) { onFailure() }
                listener.cancel()
            case .cancelled:
                pending.finish(.failure(CancellationError()))
                sink.finish()
            default:
                break
            }
        }
        listener.start(queue: localSendQueue)
        do {
            try await withCheckedThrowingContinuation { pending.attach($0) }
        } catch {
            listener.cancel()
            throw error
        }
        let server = LocalSendServer(listener: listener, port: Int32(listener.port?.rawValue ?? 0))
        Task {
            for await connection in accepted {
                guard server.track(connection) else { connection.cancel(); continue }
                Task { await server.serve(connection, hub: hub) }
            }
        }
        return server
    }

    /// The connections already accepted go on.
    func stopListening() { listener.cancel() }

    func close() {
        let open = lock.withLock {
            closed = true
            defer { connections = [:] }
            return Array(connections.values)
        }
        listener.cancel()
        open.forEach { $0.cancel() }
    }

    private func track(_ connection: NWConnection) -> Bool {
        lock.withLock {
            guard !closed, limiter.acquire(address: Self.address(of: connection)) else { return false }
            connections[ObjectIdentifier(connection)] = connection
            return true
        }
    }

    private func untrack(_ connection: NWConnection) {
        lock.withLock {
            connections.removeValue(forKey: ObjectIdentifier(connection))
            limiter.release(address: Self.address(of: connection))
        }
    }

    private static func address(of connection: NWConnection) -> String { LocalSendNet.host(of: connection.endpoint) ?? "" }

    private func serve(_ connection: NWConnection, hub: LocalSendHub) async {
        let stream = LocalSendStream(connection)
        let id = ObjectIdentifier(stream)
        defer {
            stream.close()
            untrack(connection)
            Task {
                await hub.releaseLargeBody(stream)
                await hub.connectionClosed(id)
            }
        }
        do {
            try await stream.open(timeout: 5)
            guard let address = LocalSendNet.host(of: connection.endpoint) else { return }
            let sender = Sender(address: address, certificate: LocalSendTLS.clientFingerprint(of: connection))
            while let reader = try await stream.readHead(idle: Self.requestIdle) {
                guard let request = reader.request() else {
                    try await respond(stream, LocalSendReceiver.companion.badRequest(), keepAlive: false)
                    return
                }
                guard try await handle(request, remainder: reader.remainder(), sender: sender, stream: stream, hub: hub) else { return }
            }
        } catch is HttpTooLarge {
            // A body that is too large is answered where it is read.
            try? await refuse(stream, LocalSendReceiver.companion.headTooLarge())
        } catch {
            localSendLog.debug("Connection ended: \(error.localizedDescription, privacy: .public)")
        }
    }

    private struct Sender {
        let address: String
        let certificate: String?
    }

    /// Whether the connection may carry another request.
    private func handle(_ request: HttpRequestHead, remainder: Data, sender: Sender, stream: LocalSendStream, hub: LocalSendHub) async throws -> Bool {
        let address = sender.address
        let route = LocalSendReceiver.companion.route(method: request.method, path: request.path)
        let keepAlive = HttpCodec.shared.keepAlive(request: request)
        let body = HttpBody.companion.ofRequest(head: request)
        if body.kind == .invalid {
            try await respond(stream, LocalSendReceiver.companion.badRequest(), keepAlive: false)
            return false
        }
        // The body has to be read to find the next request.
        var json = Data()
        if route != .notFound, route != .upload {
            guard let read = try await readJson(request, body, limit: Int(LocalSendReceiver.companion.maxBodyBytes(route: route)),
                                                remainder: remainder, stream: stream, hub: hub) else { return false }
            json = read
        }
        let reply: HttpReply
        switch route {
        case .info:
            reply = await hub.info(query: request.query)
        case .register_:
            reply = await hub.register(body: json, address: address, certificate: sender.certificate)
        case .prepareUpload:
            // The answer may wait for the user. A sender that gives up closes the connection, which withdraws the offer; whatever arrives instead is
            // the next request.
            let id = ObjectIdentifier(stream)
            let watch = Task { () -> Data? in
                let next = (try? await stream.read(idle: BeamOverEngine.askTimeout + Self.requestIdle)) ?? nil
                if next == nil { await hub.connectionClosed(id) }
                return next
            }
            let answer = await hub.prepareUpload(query: request.query, body: json, address: address, certificate: sender.certificate, stream: stream)
            let reuse = keepAlive && !answer.close
            do {
                try await respond(stream, answer, keepAlive: reuse)
            } catch {
                await hub.answerLost(id)
                throw error
            }
            guard reuse, let ahead = await watch.value else { return false }
            stream.unread(ahead)
            return true
        case .upload:
            return try await upload(request, body: body, remainder: remainder, keepAlive: keepAlive, address: address, stream: stream, hub: hub)
        case .cancel:
            reply = await hub.cancel(query: request.query, address: address)
        default:
            try await refuse(stream, LocalSendReceiver.companion.notFound())
            return false
        }
        let reuse = keepAlive && !reply.close
        try await respond(stream, reply, keepAlive: reuse)
        return reuse
    }

    /// Another connection already buffers a large body.
    private struct LargeBodyTaken: Error {}

    /// Nil after answering 400, 409 or 413.
    private func readJson(_ request: HttpRequestHead, _ body: HttpBody, limit: Int, remainder: Data, stream: LocalSendStream,
                          hub: LocalSendHub) async throws -> Data? {
        let large = Int(LocalSendReceiver.companion.LARGE_BODY_BYTES)
        var json = Data()
        var mayBeLarge = false
        func allow(_ size: Int64) async throws {
            if size > Int64(limit) { throw HttpTooLarge() }
            guard size > Int64(large), !mayBeLarge else { return }
            mayBeLarge = await hub.reserveLargeBody(stream)
            if !mayBeLarge { throw LargeBodyTaken() }
        }
        let deadline = Task {
            try await Task.sleep(for: .seconds(Self.jsonTime))
            localSendLog.error("A request took too long, closing its connection")
            stream.close()
        }
        defer { deadline.cancel() }
        let complete: Bool
        do {
            if body.kind == .length { try await allow(body.length) }
            try await proceed(request, stream)
            complete = try await stream.readBody(body, first: remainder, idle: Self.requestIdle) { payload in
                try await allow(Int64(json.count + payload.count))
                json.append(payload)
            }
        } catch is HttpTooLarge {
            try await refuse(stream, LocalSendReceiver.companion.bodyTooLarge())
            return nil
        } catch is LargeBodyTaken {
            try await refuse(stream, LocalSendReceiver.companion.bodySlotTaken())
            return nil
        }
        guard complete else {
            try await respond(stream, LocalSendReceiver.companion.badRequest(), keepAlive: false)
            return nil
        }
        return json
    }

    private func proceed(_ request: HttpRequestHead, _ stream: LocalSendStream) async throws {
        guard HttpCodec.shared.expectsContinue(request: request) else { return }
        try await stream.write(LocalSendBridge.shared.data(bytes: HttpCodec.shared.continueResponse()))
    }

    /// Answers a request whose body is not read (any further), so that the sender gets to read why.
    private func refuse(_ stream: LocalSendStream, _ reply: HttpReply) async throws {
        try await respond(stream, reply, keepAlive: false)
        await stream.drain(for: Self.drainTime)
    }

    private func upload(_ request: HttpRequestHead, body: HttpBody, remainder: Data, keepAlive: Bool, address: String,
                        stream: LocalSendStream, hub: LocalSendHub) async throws -> Bool {
        guard let start = await hub.beginUpload(query: request.query, address: address, stream: stream) else { return false }
        guard let ticket = start.ticket else {
            let refusal = start.reply ?? LocalSendReceiver.companion.badRequest()
            try await refuse(stream, refusal)
            return false
        }
        defer { Task { @MainActor in ReceivedFiles.removeLeftoversOnce(in: ReceivedFolder.url) } }
        // Set while a file exists on disk that must go if the upload does not complete.
        var partial: URL?
        var finished = false
        do {
            // Refused before its bytes come, not when the disk is full.
            guard ReceivedFiles.hasRoom(for: ticket.expectedSize, in: ReceivedFolder.url) else {
                localSendLog.error("Upload \(ticket.fileId, privacy: .public): \(ticket.expectedSize) bytes don't fit on the disk")
                throw BeamOverError(.noSpace)
            }
            try await proceed(request, stream)
            // Only a complete, verified file gets its real name (`claim`); a crash leaves no half file under one.
            try FileManager.default.createDirectory(at: ReceivedFolder.url, withIntermediateDirectories: true)
            let temporary = try ReceivedFiles.createPartial(in: ReceivedFolder.url)
            partial = temporary
            var hasher = ticket.expectedSha256 != nil ? SHA256() : nil
            var written: Int64 = 0
            var unreported: Int64 = 0
            var lastReport = Date.distantPast
            let complete: Bool
            do {
                let handle = try FileHandle(forWritingTo: temporary)
                defer { try? handle.close() }
                complete = try await stream.readBody(body, first: remainder, idle: Self.requestIdle) { payload in
                    guard written + Int64(payload.count) <= ticket.expectedSize else { throw BeamOverError("More than the announced \(ticket.expectedSize) bytes") }
                    try handle.write(contentsOf: payload)
                    hasher?.update(data: payload)
                    written += Int64(payload.count)
                    unreported += Int64(payload.count)
                    if Date().timeIntervalSince(lastReport) > 0.1 {
                        let bytes = unreported
                        unreported = 0
                        lastReport = Date()
                        Task { await hub.uploaded(ticket.sessionId, bytes: bytes) }
                    }
                }
            }
            if unreported > 0 { await hub.uploaded(ticket.sessionId, bytes: unreported) }
            var status = UploadStatus.failed
            if complete {
                let digest = hasher.map { $0.finalize().map { String(format: "%02x", $0) }.joined() }
                status = ticket.statusFor(writtenBytes: written, actualSha256: digest)
            }
            var saved: ReceivedFile?
            if status == .saved {
                if let modified = ticket.modifiedMillis { Self.setModified(temporary, millis: modified.int64Value) }
                let target = try claim(temporary, for: ticket)
                partial = target.url
                saved = ReceivedFile(name: target.url.lastPathComponent, size: written, mime: ticket.file.fileType, path: target.path)
            } else {
                localSendLog.error("Upload \(ticket.fileId, privacy: .public): \(status.name, privacy: .public) after \(written) of \(ticket.expectedSize) bytes")
            }
            finished = true
            let reply = await hub.finishUpload(ticket, status: status, file: saved, stream: stream)
            // Saved and kept, unless the session was cancelled or timed out meanwhile: then nobody will see it.
            if status == .saved && reply.status == 200 { partial = nil }
            if let partial { try? FileManager.default.removeItem(at: partial) }
            let reuse = keepAlive && complete && !reply.close
            try await respond(stream, reply, keepAlive: reuse)
            return reuse
        } catch {
            if let partial { try? FileManager.default.removeItem(at: partial) }
            if !finished {
                localSendLog.error("Upload \(ticket.fileId, privacy: .public) failed: \(String(describing: error), privacy: .public)")
                let reply = await hub.finishUpload(ticket, status: .failed, file: nil, stream: stream)
                // Where the connection still stands, the sender learns that the file was not saved.
                try? await refuse(stream, reply)
            }
            throw error
        }
    }

    /// Best effort: it must not fail the transfer.
    private static func setModified(_ file: URL, millis: Int64) {
        do {
            try FileManager.default.setAttributes([.modificationDate: Date(timeIntervalSince1970: Double(millis) / 1000)], ofItemAtPath: file.path)
        } catch {
            localSendLog.notice("Could not keep the date of a received file: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// Keeps the folders the sender included, but never adds to one that was there before.
    private func claim(_ temporary: URL, for ticket: UploadTicket) throws -> (url: URL, path: String) {
        var folders = ticket.relativePath.split(separator: "/").map(String.init)
        let name = Format.shared.safeFileName(name: folders.popLast() ?? "", fallback: L10n.fileFallbackName)
        if let outermost = folders.first { folders[0] = try folder(outermost, of: ticket.sessionId) }
        var directory = ReceivedFolder.url
        for folder in folders { directory.appendPathComponent(folder, isDirectory: true) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = try ReceivedFiles.publish(temporary, in: directory, name: name)
        return (url, (folders + [url.lastPathComponent]).joined(separator: "/"))
    }

    /// Files arrive side by side, so the folder itself decides who was first.
    private func folder(_ name: String, of sessionId: String) throws -> String {
        try lock.withLock {
            if folders.sessionId != sessionId { folders = (sessionId, [:]) }
            if let known = folders.names[name] { return known }
            var n = 1
            while true {
                let candidate = n == 1 ? name : "\(name) (\(n))"
                if mkdir(ReceivedFolder.url.appendingPathComponent(candidate).path, 0o777) == 0 {
                    folders.names[name] = candidate
                    return candidate
                }
                let code = errno
                guard code == EEXIST, n < 10_000 else { throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO) }
                n += 1
            }
        }
    }

    private func respond(_ stream: LocalSendStream, _ reply: HttpReply, keepAlive: Bool) async throws {
        try await stream.write(LocalSendBridge.shared.response(reply: reply, keepAlive: keepAlive))
    }
}

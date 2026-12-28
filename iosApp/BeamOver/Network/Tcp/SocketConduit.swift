import Foundation

/// An accepted connection on a BSD socket. The descriptor is closed when the object goes away, and every queued call holds the
/// object, so a late one never touches a reused descriptor.
final class SocketConduit: Conduit, @unchecked Sendable {
    let chunkSize = tcpChunkSize
    /// A blocking send returns only when all of it is in the socket's buffer: slices show progress.
    private static let slice = 128 * 1024
    /// One chunk on its way out and two read ahead from the disk.
    private let window = SendWindow(depth: 3)
    /// Kept from read to read. Only touched on `reads`.
    private var scratch: UnsafeMutableRawBufferPointer?
    /// The address at the other end; "?" if it was gone at once.
    let peer: String
    private let fd: Int32
    private let reads = DispatchQueue(label: "dev.hansholz.beamover.socket.read", qos: .userInitiated)
    private let writes = DispatchQueue(label: "dev.hansholz.beamover.socket.write", qos: .userInitiated)

    init(fd: Int32) {
        self.fd = fd
        peer = Self.peer(of: fd)
        _ = fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) & ~O_NONBLOCK)
        var on: Int32 = 1
        let size = socklen_t(MemoryLayout<Int32>.size)
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, size)
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &on, size)
        // As in `Tcp.keepAliveOptions`.
        setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &on, size)
        var idle: Int32 = 10, interval: Int32 = 5, count: Int32 = 3
        setsockopt(fd, IPPROTO_TCP, TCP_KEEPALIVE, &idle, size)
        setsockopt(fd, IPPROTO_TCP, TCP_KEEPINTVL, &interval, size)
        setsockopt(fd, IPPROTO_TCP, TCP_KEEPCNT, &count, size)
    }

    deinit {
        Darwin.close(fd)
        scratch?.deallocate()
    }

    private static func peer(of fd: Int32) -> String {
        var address = sockaddr_storage()
        var length = socklen_t(MemoryLayout<sockaddr_storage>.size)
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let ok = withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getpeername(fd, $0, &length) == 0 && getnameinfo($0, length, &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0
            }
        }
        return ok ? String(cString: host) : "?"
    }

    private func abort() { shutdown(fd, SHUT_RDWR) }

    var unsent: Int {
        var bytes: Int32 = 0
        var length = socklen_t(MemoryLayout<Int32>.size)
        return getsockopt(fd, SOL_SOCKET, SO_NWRITE, &bytes, &length) == 0 ? Int(bytes) : 0
    }

    var backlog: Int { window.backlog + unsent }

    func send(_ data: Data, idle: Double) async throws {
        try await guardedIO(idle: idle, connectionLost, abort: { [self] in abort() }, unsent: { [self] in unsent }) { (pending: Pending<Void>) in
            writes.async { [self] in
                let written = write(data) { _ in pending.progressed() }
                pending.finish(written ? .success(()) : .failure(BeamOverError(connectionLost)))
            }
        }
    }

    func sendQueued(_ data: Data, idle: Double) async throws {
        try await window.enter(data.count, idle: idle, abort: { [self] in abort() }, unsent: { [self] in unsent })
        writes.async { [self] in
            window.left(write(data, progressed: window.progressed) ? nil : BeamOverError(connectionLost))
        }
    }

    func flushQueued(idle: Double) async throws {
        try await window.drain(idle: idle, abort: { [self] in abort() }, unsent: { [self] in unsent })
    }

    /// Blocks until all of `data` is in the socket's buffer. False if the connection is gone.
    private func write(_ data: Data, progressed: (Int) -> Void) -> Bool {
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return true }
            var offset = 0
            while offset < raw.count {
                let n = Darwin.send(fd, base + offset, min(Self.slice, raw.count - offset), 0)
                if n < 0 && errno == EINTR { continue }
                if n <= 0 {
                    beamOverLog.error("TCP send failed: errno \(errno)")
                    return false
                }
                offset += n
                progressed(n)
            }
            return true
        }
    }

    func receive(max: Int, idle: Double, _ message: String) async throws -> Data {
        try await guardedIO(idle: idle, message, abort: { [self] in abort() }, unsent: { [self] in unsent }) { (pending: Pending<Data>) in
            reads.async { [self] in
                let buffer = scratch ?? .allocate(byteCount: tcpChunkSize, alignment: 16)
                scratch = buffer
                var n = 0
                repeat {
                    n = recv(fd, buffer.baseAddress, min(max, buffer.count), 0)
                } while n < 0 && errno == EINTR
                if n > 0 { pending.finish(.success(Data(bytes: buffer.baseAddress!, count: n))) }
                else { pending.finish(.failure(BeamOverError(connectionLost))) }
            }
        }
    }

    func close() { abort() }
}

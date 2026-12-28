import Foundation
import BeamOverCore

/// Listens on a random port on all interfaces and hands out the connection of the client that knows the key.
///
/// A BSD socket, not an `NWListener`: Network.framework sends on accepted connections at a third of the speed (5–8 instead of
/// 17 MB/s, measured Mac → Pixel Tablet), and on the LAN route the sender is the server.
final class TcpServer: @unchecked Sendable {
    private let fd: Int32
    private let source: DispatchSourceRead
    private let incoming: AsyncStream<SocketConduit>
    private let continuation: AsyncStream<SocketConduit>.Continuation
    private let greetings: Greetings
    let port: Int32

    private init(fd: Int32, port: Int32) {
        self.fd = fd
        self.port = port
        (incoming, continuation) = AsyncStream.makeStream(of: SocketConduit.self)
        greetings = Greetings()
        source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: transferQueue)
        source.setEventHandler { [fd, continuation, greetings] in
            while true {
                let client = Darwin.accept(fd, nil, nil)
                guard client >= 0 else { return } // EWOULDBLOCK: all pending connections taken
                let connection = SocketConduit(fd: client) // dropping it closes the connection
                if greetings.begin(connection.peer) { continuation.yield(connection) }
            }
        }
        source.setCancelHandler { [fd] in Darwin.close(fd) }
        source.resume()
    }

    static func start() async throws -> TcpServer {
        let fd = socket(AF_INET6, SOCK_STREAM, IPPROTO_TCP)
        guard fd >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        var off: Int32 = 0, on: Int32 = 1
        setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &off, socklen_t(MemoryLayout<Int32>.size)) // IPv4 too
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, socklen_t(MemoryLayout<Int32>.size))
        var address = sockaddr_in6()
        address.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
        address.sin6_family = sa_family_t(AF_INET6)
        address.sin6_addr = in6addr_any
        address.sin6_port = 0
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in6>.size)) }
        }
        guard bound == 0, listen(fd, 8) == 0 else {
            let code = errno
            Darwin.close(fd)
            throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
        }
        _ = fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK)
        var actual = sockaddr_in6()
        var length = socklen_t(MemoryLayout<sockaddr_in6>.size)
        _ = withUnsafeMutablePointer(to: &actual) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &length) }
        }
        return TcpServer(fd: fd, port: Int32(UInt16(bigEndian: actual.sin6_port)))
    }

    /// The connections whose handshake is not over. What is too many is closed at once: waiting, strangers would hold up the receiver, and
    /// take the process's file descriptors.
    private final class Greetings: @unchecked Sendable {
        private let lock = NSLock()
        /// A receiver connects to each of our addresses.
        private let limiter = ConnectionLimiter(maxTotal: 16, maxPerAddress: 6)

        func begin(_ address: String) -> Bool { lock.withLock { limiter.acquire(address: address) } }
        func end(_ address: String) { lock.withLock { limiter.release(address: address) } }
    }

    /// The handshakes run side by side, so a stray one (a port scan) never holds up the real one. A peer that opened several connections
    /// completes only one.
    func accept(key: String, timeout: Double) async throws -> SecureStream {
        try await withTimeout(timeout, String(localized: "The other device didn't connect")) { [incoming, greetings] in
            let (greeted, sink) = AsyncStream.makeStream(of: SecureStream.self)
            let greeter = Task {
                await withDiscardingTaskGroup { group in
                    for await connection in incoming {
                        let address = connection.peer
                        group.addTask {
                            defer { greetings.end(address) }
                            guard let stream = try? await StreamHandshake.accept(connection, key: key) else { return }
                            beamOverLog.info("TCP accepted \(address, privacy: .public)")
                            if case .terminated = sink.yield(stream) { stream.close() }
                        }
                    }
                }
                sink.finish()
            }
            defer { greeter.cancel() }
            for await stream in greeted { return stream }
            throw CancellationError()
        }
    }

    func close() {
        source.cancel()
        continuation.finish()
    }
}

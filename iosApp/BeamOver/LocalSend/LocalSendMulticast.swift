import Foundation
import Network
import BeamOverCore

/// Without the `com.apple.developer.networking.multicast` entitlement the group either fails to start (`.blocked`) or, as on iPadOS 27,
/// reports `.ready` and silently drops every datagram. So discovery trusts multicast only once a datagram arrived.
#if os(iOS)
final class LocalSendMulticast: @unchecked Sendable {
    enum State: Sendable {
        case ready
        case blocked
        /// Worth another try in a later discovery round.
        case failed(String)
    }

    private let group: NWConnectionGroup

    init?(onDatagram: @escaping @Sendable (Data, String) -> Void, onState: @escaping @Sendable (State) -> Void) {
        guard let port = NWEndpoint.Port(rawValue: UInt16(LocalSendDiscovery.shared.MULTICAST_PORT)),
              let description = try? NWMulticastGroup(for: [.hostPort(host: NWEndpoint.Host(LocalSendDiscovery.shared.MULTICAST_GROUP), port: port)])
        else { return nil }
        let parameters = NWParameters.udp
        // LocalSend and other apps may hold the same port.
        parameters.allowLocalEndpointReuse = true
        parameters.restrictToLocalNetwork()
        parameters.includePeerToPeer = false
        if let ip = parameters.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ip.version = .v4
            ip.hopLimit = UInt8(LocalSendDiscovery.shared.MULTICAST_TTL)
        }
        group = NWConnectionGroup(with: description, using: parameters)
        group.setReceiveHandler(maximumMessageSize: 65_507, rejectOversizedMessages: true) { message, content, _ in
            guard let content, let source = LocalSendNet.host(of: message.remoteEndpoint) else { return }
            onDatagram(content, source)
        }
        group.stateUpdateHandler = { [group] state in
            switch state {
            case .ready:
                onState(.ready)
            case .waiting(let error), .failed(let error):
                onState(Self.isPermissionError(error) ? .blocked : .failed("\(error)"))
                group.cancel()
            default:
                break
            }
        }
    }

    func start() { group.start(queue: localSendQueue) }

    func send(_ datagram: Data) {
        group.send(content: datagram) { error in
            if let error { localSendLog.error("Multicast send failed: \(String(describing: error), privacy: .public)") }
        }
    }

    func close() { group.cancel() }

    private static func isPermissionError(_ error: NWError) -> Bool {
        if case .posix(let code) = error { return code == .EPERM || code == .EACCES }
        return false
    }
}
#else
/// A BSD socket: `NWConnectionGroup` binds the port without `SO_REUSEPORT` and fails while the official LocalSend app runs. This way both
/// apps share the port, and each receives every datagram.
final class LocalSendMulticast: @unchecked Sendable {
    enum State: Sendable {
        case ready
        case blocked
        case failed(String)
    }

    private let onDatagram: @Sendable (Data, String) -> Void
    private let onState: @Sendable (State) -> Void
    /// Touched on `localSendQueue` only.
    private var fd: Int32 = -1
    private var source: DispatchSourceRead?
    private var closed = false
    /// The Mac's address in each LAN the group was joined on.
    private var interfaces: [in_addr] = []
    /// In a row.
    private var failures = 0
    /// As in LocalSend 1.19.
    private static let maxFailures = 10

    init?(onDatagram: @escaping @Sendable (Data, String) -> Void, onState: @escaping @Sendable (State) -> Void) {
        self.onDatagram = onDatagram
        self.onState = onState
    }

    func start() {
        localSendQueue.async { [self] in
            guard !closed, fd < 0 else { return }
            do {
                try open()
                onState(.ready)
            } catch {
                if fd >= 0 { Darwin.close(fd); fd = -1 }
                onState(.failed("\(error)"))
            }
        }
    }

    func send(_ datagram: Data) {
        localSendQueue.async { [self] in
            guard fd >= 0 else { return }
            var group = Self.groupAddress()
            for interface in interfaces {
                do {
                    try option(IPPROTO_IP, IP_MULTICAST_IF, interface, "IP_MULTICAST_IF")
                    let sent = datagram.withUnsafeBytes { bytes in
                        withUnsafePointer(to: &group) {
                            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                                sendto(fd, bytes.baseAddress, bytes.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                            }
                        }
                    }
                    try check(sent < 0 ? -1 : 0, "sendto")
                } catch {
                    localSendLog.error("Multicast send failed: \(String(describing: error), privacy: .public)")
                }
            }
        }
    }

    func close() {
        localSendQueue.async { [self] in release() }
    }

    /// On `localSendQueue`.
    private func release() {
        closed = true
        if let source {
            source.cancel()
            self.source = nil
        } else if fd >= 0 {
            Darwin.close(fd)
        }
        fd = -1
    }

    private struct SocketError: Error, CustomStringConvertible {
        let step: String
        let code: Int32
        var description: String { "\(step): \(String(cString: strerror(code)))" }
    }

    private func check(_ result: Int32, _ step: String) throws {
        if result < 0 { throw SocketError(step: step, code: errno) }
    }

    private func option<T: BitwiseCopyable>(_ level: Int32, _ name: Int32, _ value: T, _ step: String) throws {
        try check(withUnsafeBytes(of: value) { setsockopt(fd, level, name, $0.baseAddress, socklen_t($0.count)) }, step)
    }

    private func open() throws {
        fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        try check(fd, "socket")
        try option(SOL_SOCKET, SO_REUSEADDR, Int32(1), "SO_REUSEADDR")
        try option(SOL_SOCKET, SO_REUSEPORT, Int32(1), "SO_REUSEPORT")
        var any = sockaddr_in()
        any.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        any.sin_family = sa_family_t(AF_INET)
        any.sin_port = UInt16(LocalSendDiscovery.shared.MULTICAST_PORT).bigEndian
        any.sin_addr.s_addr = INADDR_ANY
        try check(withUnsafePointer(to: &any) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }, "bind")
        // One interface that fails (just going down, say) does not keep BeamOver from the others.
        var failure: Error?
        interfaces = Self.lanInterfaces().filter { interface in
            do {
                try option(IPPROTO_IP, IP_ADD_MEMBERSHIP, ip_mreq(imr_multiaddr: Self.groupAddress().sin_addr, imr_interface: interface), "join")
                return true
            } catch {
                localSendLog.error("Multicast: \(String(describing: error), privacy: .public)")
                failure = error
                return false
            }
        }
        if interfaces.isEmpty, let failure { throw failure }
        try option(IPPROTO_IP, IP_MULTICAST_TTL, UInt8(LocalSendDiscovery.shared.MULTICAST_TTL), "IP_MULTICAST_TTL")
        // BeamOver hears its own announcements, which proves that the group works.
        try option(IPPROTO_IP, IP_MULTICAST_LOOP, UInt8(1), "IP_MULTICAST_LOOP")
        try check(fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK), "nonblocking")
        let socket = fd
        let source = DispatchSource.makeReadSource(fileDescriptor: socket, queue: localSendQueue)
        source.setEventHandler { [weak self] in self?.drain() }
        source.setCancelHandler { Darwin.close(socket) }
        self.source = source
        source.resume()
    }

    private func drain() {
        var buffer = [UInt8](repeating: 0, count: 65_536)
        while fd >= 0 {
            var from = sockaddr_in()
            var length = socklen_t(MemoryLayout<sockaddr_in>.size)
            let count = buffer.withUnsafeMutableBytes { bytes in
                withUnsafeMutablePointer(to: &from) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, bytes.baseAddress, bytes.count, 0, $0, &length) }
                }
            }
            guard count >= 0 else {
                let code = errno
                if code == EINTR { continue }
                guard code != EAGAIN else { return }
                failures += 1
                localSendLog.error("Multicast receive failed: \(String(cString: strerror(code)), privacy: .public)")
                if failures >= Self.maxFailures {
                    release()
                    onState(.failed("receive: \(String(cString: strerror(code)))"))
                }
                return
            }
            failures = 0
            guard count > 0 else { continue }
            var text = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &from.sin_addr, &text, socklen_t(INET_ADDRSTRLEN)) != nil else { continue }
            onDatagram(Data(buffer[0..<count]), String(cString: text))
        }
    }

    /// One per network: with cable and Wi-Fi in the same one, every datagram would come and go twice.
    private static func lanInterfaces() -> [in_addr] {
        var networks: [String] = []
        for network in Interfaces.wifiNetworks() where !Ipv4.shared.sharesSubnet(a: networks, b: [network]) { networks.append(network) }
        guard !networks.isEmpty else { return [in_addr(s_addr: INADDR_ANY)] }
        return networks.compactMap { network in
            var address = in_addr()
            return inet_pton(AF_INET, String(network.prefix { $0 != "/" }), &address) == 1 ? address : nil
        }
    }

    private static func groupAddress() -> sockaddr_in {
        var group = sockaddr_in()
        group.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        group.sin_family = sa_family_t(AF_INET)
        group.sin_port = UInt16(LocalSendDiscovery.shared.MULTICAST_PORT).bigEndian
        _ = inet_pton(AF_INET, LocalSendDiscovery.shared.MULTICAST_GROUP, &group.sin_addr)
        return group
    }
}
#endif

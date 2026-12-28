import Foundation
import Darwin
import Network

/// IPv4 addresses of the local network interfaces, Wi-Fi and Ethernet.
enum Interfaces {
    static func isLocalNetwork(_ name: String) -> Bool {
        #if os(iOS)
        // bridge100 carries the guests of the own Personal Hotspot; iOS has no other bridges.
        name.hasPrefix("en") || name.hasPrefix("bridge")
        #else
        // Not bridges: on a Mac they may just as well be a virtual machine's network, which no peer can reach.
        name.hasPrefix("en")
        #endif
    }

    /// "a.b.c.d/prefix" for every address on those interfaces, or only on `only`, e.g. "en0".
    static func wifiNetworks(on only: String? = nil) -> [String] {
        var result: [String] = []
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let first = list else { return [] }
        defer { freeifaddrs(list) }
        for pointer in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let entry = pointer.pointee
            guard let address = entry.ifa_addr, address.pointee.sa_family == UInt8(AF_INET) else { continue }
            let flags = Int32(entry.ifa_flags)
            guard flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0 else { continue }
            let name = String(cString: entry.ifa_name)
            guard isLocalNetwork(name), only == nil || name == only else { continue }
            guard let ip = ipv4(address), let mask = entry.ifa_netmask.flatMap(ipv4) else { continue }
            if ip.hasPrefix("169.254.") { continue }
            result.append("\(ip)/\(prefixLength(mask))")
        }
        return result
    }

    /// Likely router addresses after joining a hotspot: the default gateway and the ".1" of every subnet in `networks`.
    static func gatewayCandidates(of networks: [String], on only: String? = nil) -> [String] {
        var result: [String] = []
        if let gateway = wifiGateway(on: only) { result.append(gateway) }
        for network in networks {
            let parts = network.split(separator: "/")
            guard parts.count == 2, let prefix = Int(parts[1]), prefix > 0, prefix < 31,
                  let ip = IPv4Address(String(parts[0])) else { continue }
            let value = ip.rawValue.reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            let first = (value & (UInt32.max << UInt32(32 - prefix))) + 1
            guard first != value else { continue }
            let dotted = (0..<4).map { String((first >> UInt32(24 - $0 * 8)) & 0xff) }.joined(separator: ".")
            if !result.contains(dotted) { result.append(dotted) }
        }
        return result
    }

    // <net/route.h> is not part of the iOS SDK; its stable Darwin ABI values.
    private static let rtfGateway: Int32 = 0x2
    private static let rtaDst: Int32 = 0x1
    private static let rtaGateway: Int32 = 0x2
    /// sizeof(struct rt_msghdr): msglen u16, version u8, type u8, index u16 @4, flags @8, addrs @12, …, rt_metrics.
    private static let rtHeaderSize = 92

    /// The default gateway, from the routing table (sysctl NET_RT_FLAGS / RTF_GATEWAY).
    static func wifiGateway(on only: String? = nil) -> String? {
        let indices = Set(localInterfaceIndices(on: only))
        guard !indices.isEmpty else { return nil }
        var mib: [Int32] = [CTL_NET, PF_ROUTE, 0, AF_INET, NET_RT_FLAGS, rtfGateway]
        var length = 0
        guard sysctl(&mib, u_int(mib.count), nil, &length, nil, 0) == 0, length > 0 else { return nil }
        var buffer = [UInt8](repeating: 0, count: length)
        guard sysctl(&mib, u_int(mib.count), &buffer, &length, nil, 0) == 0 else { return nil }
        return buffer.withUnsafeBytes { raw -> String? in
            var offset = 0
            let headerSize = rtHeaderSize
            while offset + headerSize <= length {
                let messageLength = Int(raw.loadUnaligned(fromByteOffset: offset, as: UInt16.self))
                let index = Int(raw.loadUnaligned(fromByteOffset: offset + 4, as: UInt16.self))
                let addrs = raw.loadUnaligned(fromByteOffset: offset + 12, as: Int32.self)
                guard messageLength > 0 else { break }
                defer { offset += messageLength }
                guard indices.contains(index), addrs & rtaDst != 0, addrs & rtaGateway != 0 else { continue }
                // Socket addresses follow the header, each padded to 4 bytes: DST, then GATEWAY.
                var cursor = offset + headerSize
                var destination: UInt32?
                var gateway: String?
                for bit in [rtaDst, rtaGateway] {
                    guard cursor + 2 <= offset + messageLength else { break }
                    let length = Int(raw[cursor])
                    let family = raw[cursor + 1]
                    if family == UInt8(AF_INET), cursor + 8 <= offset + messageLength {
                        let bytes = (4..<8).map { raw[cursor + $0] }
                        if bit == rtaDst { destination = bytes.reduce(UInt32(0)) { $0 << 8 | UInt32($1) } }
                        else { gateway = bytes.map(String.init).joined(separator: ".") }
                    }
                    cursor += length > 0 ? (length + 3) & ~3 : 4
                }
                if destination == 0, let gateway, gateway != "0.0.0.0" { return gateway }
            }
            return nil
        }
    }

    private static func localInterfaceIndices(on only: String?) -> [Int] {
        guard let list = if_nameindex() else { return [] }
        defer { if_freenameindex(list) }
        var result: [Int] = []
        var entry = list
        while entry.pointee.if_index != 0, let name = entry.pointee.if_name.map({ String(cString: $0) }) {
            if isLocalNetwork(name), only == nil || name == only { result.append(Int(entry.pointee.if_index)) }
            entry += 1
        }
        return result
    }

    private static func ipv4(_ address: UnsafeMutablePointer<sockaddr>) -> String? {
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        guard getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { return nil }
        return String(cString: host)
    }

    private static func prefixLength(_ mask: String) -> Int {
        mask.split(separator: ".").compactMap { UInt8($0) }.reduce(0) { $0 + $1.nonzeroBitCount }
    }
}

extension NWParameters {
    /// No cellular and no VPN tunnel. Never "Wi-Fi only": a cable, the own Personal Hotspot's bridge and the simulator's en0 count as wired.
    func restrictToLocalNetwork() {
        prohibitedInterfaceTypes = [.cellular, .other]
    }
}

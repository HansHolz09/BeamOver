import Foundation
import Network
import os
import BeamOverCore

let localSendLog = Logger(subsystem: "dev.hansholz.beamover", category: "LocalSend")

/// All LocalSend socket callbacks run here, apart from BeamOver's own transfer queue.
let localSendQueue = DispatchQueue(label: "dev.hansholz.beamover.localsend", qos: .userInitiated)

extension DeviceType {
    #if os(iOS)
    static let thisDevice = DeviceType.mobile
    #else
    static let thisDevice = DeviceType.desktop
    #endif
}

/// Monotonic; keeps counting while the device sleeps.
func localSendNow() -> Int64 { Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC) / 1_000_000) }

enum LocalSendNet {
    /// A receiver checks that every request of a transfer comes from the same address.
    static func parameters(tls: NWProtocolTLS.Options?, connectTimeout: Int = 3) -> NWParameters {
        let tcp = Tcp.keepAliveOptions()
        tcp.connectionTimeout = connectTimeout
        let parameters = NWParameters(tls: tls, tcp: tcp)
        parameters.restrictToLocalNetwork()
        parameters.includePeerToPeer = false
        parameters.serviceClass = .responsiveData
        return parameters
    }

    /// As plain IP text, the form the shared core compares.
    static func host(of endpoint: NWEndpoint?) -> String? {
        guard case .hostPort(let host, _) = endpoint else { return nil }
        let text: String
        switch host {
        case .ipv4(let address): text = "\(address)"
        case .ipv6(let address): text = "\(address)"
        case .name(let name, _): text = name
        @unknown default: return nil
        }
        return LocalSendAddress.shared.normalize(address: text)
    }
}

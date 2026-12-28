import CoreWLAN

/// Joins one of the Mac's known networks with the password airportd keeps, which CoreWLAN's own calls can't
/// (`associate(to:password: nil)` fails with -3900). Through the `CWFInterface` that CoreWLAN itself uses, as a
/// new one talks to a service that needs Apple-only entitlements. The association is not verified on a device
/// yet: every selector is checked, and the restore goes on with auto-join if anything is missing or refused.
enum KnownNetworkJoin {
    enum Result: Sendable, CustomStringConvertible {
        case joined
        case unavailable
        /// Names need Location access.
        case notFound(String)
        case failed(Int, String)

        var description: String {
            switch self {
            case .joined: "joined"
            case .unavailable: "CoreWiFi calls unavailable"
            case .notFound(let what): "not found (\(what))"
            case .failed(let code, let detail): "failed (\(code): \(detail))"
            }
        }
    }

    private struct Calls: @unchecked Sendable {
        let interfaceClass: AnyClass
        let parametersClass: NSObject.Type
        let coreWiFi: @convention(c) (AnyObject, Selector) -> AnyObject?
        let knownNetworks: @convention(c) (AnyObject, Selector, AnyObject?) -> NSArray?
        let associate: @convention(c) (AnyObject, Selector, AnyObject, AutoreleasingUnsafeMutablePointer<NSError?>?) -> ObjCBool
        let setScanResult: @convention(c) (AnyObject, Selector, AnyObject) -> Void
        let setKnownNetworkProfile: @convention(c) (AnyObject, Selector, AnyObject) -> Void
        let setRemember: @convention(c) (AnyObject, Selector, ObjCBool) -> Void
        let profileName: @convention(c) (AnyObject, Selector) -> NSString?
        let scanResultOfNetwork: @convention(c) (AnyObject, Selector) -> AnyObject?
    }

    nonisolated private static let calls: Calls? = {
        // CoreWLAN loads CoreWiFi; make sure of it without loading anything new otherwise.
        _ = dlopen("/System/Library/PrivateFrameworks/CoreWiFi.framework/CoreWiFi", RTLD_LAZY | RTLD_NOLOAD)
        guard let interfaceClass = NSClassFromString("CWFInterface"),
              let parametersClass = NSClassFromString("CWFAssocParameters") as? NSObject.Type,
              let profileClass = NSClassFromString("CWFNetworkProfile") else {
            beamOverLog.error("Mac join: CoreWiFi classes missing, no known-network join")
            return nil
        }
        func imp<T>(_ cls: AnyClass, _ name: String, _ types: String, as type: T.Type) -> T? {
            let selector = NSSelectorFromString(name)
            guard let method = class_getInstanceMethod(cls, selector), let encoding = method_getTypeEncoding(method) else {
                beamOverLog.error("Mac join: private \(name, privacy: .public) missing, no known-network join")
                return nil
            }
            let found = String(cString: encoding).filter { !$0.isNumber }
            guard found == types else {
                beamOverLog.error("Mac join: private \(name, privacy: .public) has types \(found, privacy: .public), no known-network join")
                return nil
            }
            return unsafeBitCast(method_getImplementation(method), to: type)
        }
        guard let coreWiFi = imp(CWInterface.self, "corewifi", "@@:", as: (@convention(c) (AnyObject, Selector) -> AnyObject?).self),
              let knownNetworks = imp(interfaceClass, "knownNetworkProfilesWithProperties:", "@@:@", as: (@convention(c) (AnyObject, Selector, AnyObject?) -> NSArray?).self),
              let associate = imp(interfaceClass, "associateWithParameters:error:", "B@:@^@", as: (@convention(c) (AnyObject, Selector, AnyObject, AutoreleasingUnsafeMutablePointer<NSError?>?) -> ObjCBool).self),
              let setScanResult = imp(parametersClass, "setScanResult:", "v@:@", as: (@convention(c) (AnyObject, Selector, AnyObject) -> Void).self),
              let setKnownNetworkProfile = imp(parametersClass, "setKnownNetworkProfile:", "v@:@", as: (@convention(c) (AnyObject, Selector, AnyObject) -> Void).self),
              let setRemember = imp(parametersClass, "setRememberUponSuccessfulAssociation:", "v@:B", as: (@convention(c) (AnyObject, Selector, ObjCBool) -> Void).self),
              let profileName = imp(profileClass, "networkName", "@@:", as: (@convention(c) (AnyObject, Selector) -> NSString?).self),
              let scanResultOfNetwork = imp(CWNetwork.self, "coreWiFiScanResult", "@@:", as: (@convention(c) (AnyObject, Selector) -> AnyObject?).self)
        else { return nil }
        return Calls(interfaceClass: interfaceClass, parametersClass: parametersClass, coreWiFi: coreWiFi, knownNetworks: knownNetworks, associate: associate,
                     setScanResult: setScanResult, setKnownNetworkProfile: setKnownNetworkProfile, setRemember: setRemember,
                     profileName: profileName, scanResultOfNetwork: scanResultOfNetwork)
    }()

    nonisolated static var available: Bool { calls != nil }

    /// Prefers the access point it was on (`bssid`). Blocks: call it on the WLAN queue.
    nonisolated static func join(ssid: String, bssid: String?, channel: Int?, interface: CWInterface) -> Result {
        guard let calls else { return .unavailable }
        let sel = NSSelectorFromString
        guard let coreWiFi = calls.coreWiFi(interface, sel("corewifi")), coreWiFi.isKind(of: calls.interfaceClass) else {
            return .failed(0, "no CWFInterface")
        }
        let profiles = calls.knownNetworks(coreWiFi, sel("knownNetworkProfilesWithProperties:"), nil) as? [AnyObject] ?? []
        guard let profile = profiles.first(where: { calls.profileName($0, sel("networkName")) as String? == ssid }) else {
            return .notFound("\(profiles.count) known networks, none named so")
        }
        // A fresh scan: auto-join may have filled the cache with a result from before the transfer.
        var networks: Set<CWNetwork> = []
        for scan in 0..<3 where networks.isEmpty {
            if scan > 0 { Thread.sleep(forTimeInterval: 1) }
            networks = (try? interface.scanForNetworks(withName: ssid, includeHidden: true)) ?? []
        }
        let sorted = networks.sorted { $0.rssiValue > $1.rssiValue }
        guard let network = sorted.first(where: { bssid != nil && $0.bssid == bssid }) ?? sorted.first(where: { $0.wlanChannel?.channelNumber == channel }) ?? sorted.first,
              let scanResult = calls.scanResultOfNetwork(network, sel("coreWiFiScanResult")) else {
            return .notFound("not in scan results")
        }
        let parameters = calls.parametersClass.init()
        calls.setScanResult(parameters, sel("setScanResult:"), scanResult)
        calls.setKnownNetworkProfile(parameters, sel("setKnownNetworkProfile:"), profile)
        calls.setRemember(parameters, sel("setRememberUponSuccessfulAssociation:"), true)
        var error: NSError?
        let ok = calls.associate(coreWiFi, sel("associateWithParameters:error:"), parameters, &error)
        guard ok.boolValue else {
            return .failed(error?.code ?? 0, error.map { "\($0.domain) \($0.code): \($0.localizedDescription)" } ?? "no error")
        }
        return .joined
    }
}

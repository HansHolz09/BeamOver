import CoreWLAN

/// CoreWLAN API that is not in the SDK. Each piece is checked for the expected type encoding (or C symbol)
/// before use, so a macOS update degrades to the public calls instead of crashing. They need no entitlement
/// (checked on macOS 26/27).
enum WLANPrivate {
    nonisolated private static let scanSelector = NSSelectorFromString("scanForNetworksWithChannels:ssid:bssid:error:")
    nonisolated private static let associateSelector = NSSelectorFromString("associateToNetwork:password:forceBSSID:remember:possiblyHidden:error:")

    nonisolated private static func implementation(_ selector: Selector, types expected: String) -> IMP? {
        guard let method = class_getInstanceMethod(CWInterface.self, selector),
              let encoding = method_getTypeEncoding(method) else { return nil }
        let types = String(cString: encoding).filter { !$0.isNumber }
        guard types == expected else {
            beamOverLog.error("Mac join: private \(NSStringFromSelector(selector), privacy: .public) has types \(types, privacy: .public), not using it")
            return nil
        }
        return method_getImplementation(method)
    }

    private typealias ScanFunction = @convention(c) (AnyObject, Selector, NSSet, NSString?, NSString?, AutoreleasingUnsafeMutablePointer<NSError?>?) -> NSSet?
    nonisolated private static let scanFunction: ScanFunction? = implementation(scanSelector, types: "@@:@@@o^@")
        .map { unsafeBitCast($0, to: ScanFunction.self) }

    private typealias AssociateFunction = @convention(c) (AnyObject, Selector, CWNetwork, NSString?, ObjCBool, ObjCBool, ObjCBool, AutoreleasingUnsafeMutablePointer<NSError?>?) -> ObjCBool
    nonisolated private static let associateFunction: AssociateFunction? = implementation(associateSelector, types: "B@:@@BBBo^@")
        .map { unsafeBitCast($0, to: AssociateFunction.self) }

    /// `int CWInterfaceStartAutoJoin(CFStringRef interfaceName)`
    private typealias StartAutoJoinFunction = @convention(c) (CFString) -> Int32
    nonisolated private static let startAutoJoinFunction: StartAutoJoinFunction? = {
        guard let handle = dlopen("/System/Library/Frameworks/CoreWLAN.framework/CoreWLAN", RTLD_LAZY | RTLD_NOLOAD),
              let symbol = dlsym(handle, "CWInterfaceStartAutoJoin") else { return nil }
        return unsafeBitCast(symbol, to: StartAutoJoinFunction.self)
    }()

    nonisolated static var canScanChannels: Bool { scanFunction != nil }

    nonisolated static var summary: String {
        "scan \(scanFunction != nil ? "yes" : "no"), associate \(associateFunction != nil ? "yes" : "no"), auto-join \(startAutoJoinFunction != nil ? "yes" : "no"), known join \(KnownNetworkJoin.available ? "yes" : "no")"
    }

    /// Nil when the private call is unavailable.
    nonisolated static func scan(_ interface: CWInterface, channels: Set<CWChannel>) throws -> Set<CWNetwork>? {
        guard let scanFunction else { return nil }
        var error: NSError?
        let result = scanFunction(interface, scanSelector, channels as NSSet, nil, nil, &error)
        if let result { return result as? Set<CWNetwork> ?? [] }
        throw error ?? NSError(domain: NSPOSIXErrorDomain, code: Int(EIO))
    }

    /// The private call does not add the network to the known networks; the public fallback always does.
    nonisolated static func associate(_ interface: CWInterface, to network: CWNetwork, password: String) throws {
        guard let associateFunction else {
            try interface.associate(to: network, password: password)
            return
        }
        var error: NSError?
        let ok = associateFunction(interface, associateSelector, network, password as NSString, false, false, false, &error)
        if !ok.boolValue { throw error ?? NSError(domain: NSPOSIXErrorDomain, code: Int(EIO)) }
    }

    /// False when the call is unavailable or refused.
    @discardableResult
    nonisolated static func startAutoJoin(_ interfaceName: String) -> Bool {
        guard let startAutoJoinFunction else { return false }
        let status = startAutoJoinFunction(interfaceName as CFString)
        if status != 0 { beamOverLog.error("Mac join: CWInterfaceStartAutoJoin returned \(status)") }
        return status == 0
    }
}

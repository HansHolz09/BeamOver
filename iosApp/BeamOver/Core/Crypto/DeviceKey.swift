import Foundation
import Security
import BeamOverCore

/// The static key that makes this device who it is to others, and the id derived from it.
struct DeviceKey: @unchecked Sendable {
    let pair: AppleKeyPair
    let id: String

    fileprivate init(_ pair: AppleKeyPair) {
        self.pair = pair
        id = CryptoBridge.shared.deviceId(publicKey: pair.publicKey)
    }
}

/// Keeps the device's key in the Keychain group that app and share extension share. Either may make it, and then both use what is stored.
enum DeviceKeyStore {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var loaded: DeviceKey?

    /// Nil while the Keychain is locked (until the first unlock after a restart) or fails: then there is no identity, and nobody may be
    /// told a provisional one. Ask again later.
    static var current: DeviceKey? {
        lock.withLock {
            if loaded == nil { loaded = loadOrCreate() }
            return loaded
        }
    }

    /// The first unlock after a restart is still to come: what is stored is there, but unreadable.
    static var isLocked: Bool {
        lock.withLock {
            guard loaded == nil, case .failure(let status) = read() else { return false }
            return status == errSecInteractionNotAllowed
        }
    }

    private enum Reading {
        case found(Data)
        case missing
        case failure(OSStatus)
    }

    private static func loadOrCreate() -> DeviceKey? {
        CryptoKitProvider.install()
        switch read() {
        case .found(let data): return decode(data)
        case .failure(let status):
            beamOverLog.error("Identity: the Keychain can't be read: \(status)")
            return nil
        case .missing: break
        }
        let status = add(CryptoBridge.shared.encode(pair: CryptoKitProvider().generateKeyPair()))
        guard status == errSecSuccess || status == errSecDuplicateItem else {
            beamOverLog.error("Identity: the Keychain takes no key: \(status)")
            return nil
        }
        // App and extension may get here at the same time: what counts is what is stored.
        guard case .found(let data) = read() else { return nil }
        beamOverLog.info("Identity: \(status == errSecSuccess ? "created" : "created by the other process", privacy: .public)")
        return decode(data)
    }

    private static func decode(_ data: Data) -> DeviceKey? {
        guard let pair = CryptoBridge.shared.decodeKeyPair(stored: data) else {
            beamOverLog.fault("Identity: the stored key is damaged")
            return nil
        }
        return DeviceKey(pair)
    }

    private static func add(_ data: Data) -> OSStatus {
        #if DEBUG && targetEnvironment(simulator)
        if let unsignedStore {
            unsignedStore.set(data, forKey: unsignedKey)
            return errSecSuccess
        }
        #endif
        var item = query
        item[kSecValueData] = data
        // Never synced or restored to another device, which would make two devices the same one.
        item[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(item as CFDictionary, nil)
    }

    private static func read() -> Reading {
        #if DEBUG && targetEnvironment(simulator)
        if let unsignedStore { return unsignedStore.data(forKey: unsignedKey).map { .found($0) } ?? .missing }
        #endif
        var query = query
        query[kSecReturnData] = true
        query[kSecMatchLimit] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecSuccess, let data = item as? Data { return .found(data) }
        return status == errSecItemNotFound ? .missing : .failure(status)
    }

    private static let query: [CFString: Any] = {
        var query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: "dev.hansholz.beamover.identity",
            kSecAttrAccount: "device-key",
        ]
        #if os(macOS)
        // Access groups exist only in the data protection keychain; without this flag macOS uses the login keychain.
        query[kSecUseDataProtectionKeychain] = true
        #endif
        guard let group = Bundle.main.object(forInfoDictionaryKey: "BeamOverKeychainGroup") as? String else { return query }
        var shared = query
        shared[kSecAttrAccessGroup] = group
        return shared
    }()

    #if DEBUG && targetEnvironment(simulator)
    /// A simulator build without a signature gets no Keychain, not even the default group.
    nonisolated(unsafe) private static let unsignedStore: UserDefaults? =
        SecItemCopyMatching(query as CFDictionary, nil) == errSecMissingEntitlement ? UserDefaults(suiteName: ShareInbox.appGroup) : nil
    private static let unsignedKey = "simulatorDeviceKey"
    #endif
}

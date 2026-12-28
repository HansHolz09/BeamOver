import Foundation
import Security
import BeamOverCore

/// An RSA-2048 key and a self-signed certificate in the Keychain group shared by app and share extension. LocalSend identifies a device
/// by its certificate, so it is made once, and only by the app.
struct LocalSendIdentity: @unchecked Sendable {
    let identity: SecIdentity
    let fingerprint: String

    private static let label = "dev.hansholz.beamover.localsend"
    private static let keyTag = Data("dev.hansholz.beamover.localsend.key".utf8)
    /// Never synced or restored to another device, which would make two devices claim the same fingerprint.
    private static let accessible = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly

    /// Nil only in a build without the Info.plist key; the Keychain then uses the process's default group.
    private static let accessGroup = Bundle.main.object(forInfoDictionaryKey: "BeamOverKeychainGroup") as? String

    private static let keyQuery: [CFString: Any] = [
        kSecClass: kSecClassKey,
        kSecAttrKeyClass: kSecAttrKeyClassPrivate,
        kSecAttrApplicationTag: keyTag,
    ]
    private static let certificateQuery: [CFString: Any] = [
        kSecClass: kSecClassCertificate,
        kSecAttrLabel: label,
    ]

    /// Blocks, the first time for a few hundred milliseconds: call it off the main actor.
    static func loadOrCreate() throws -> LocalSendIdentity {
        // Only "not there" may lead to a new identity; the Keychain may also be busy, or locked until the first unlock.
        do {
            let key: SecKey = try copyItem(inShared(keyQuery))
            let certificate: SecCertificate = try copyItem(inShared(certificateQuery))
            if let stored = make(certificate: certificate, key: key) { return stored }
            localSendLog.error("The stored key and certificate do not form an identity")
        } catch let error as KeychainError {
            guard error.status == errSecItemNotFound else {
                localSendLog.error("Reading the identity failed: \(error.status)")
                throw BeamOverError("LocalSend: reading the identity failed (\(error.status))")
            }
        }
        // A half-created identity (key without certificate) is useless.
        removeStored()
        let created = try create()
        localSendLog.info("Created identity \(created.fingerprint, privacy: .public)")
        return created
    }

    /// Nil if the app has not made it yet: the share extension must never give BeamOver a second fingerprint.
    static func loadShared() -> LocalSendIdentity? {
        guard let key: SecKey = try? copyItem(inShared(keyQuery)),
              let certificate: SecCertificate = try? copyItem(inShared(certificateQuery))
        else { return nil }
        return make(certificate: certificate, key: key)
    }

    private static func inShared(_ query: [CFString: Any]) -> [CFString: Any] {
        var query = query
        if let accessGroup { query[kSecAttrAccessGroup] = accessGroup }
        #if os(macOS)
        // Access groups exist only in the data protection keychain; without this flag macOS uses the login keychain.
        query[kSecUseDataProtectionKeychain] = true
        #endif
        return query
    }

    private static func create() throws -> LocalSendIdentity {
        var error: Unmanaged<CFError>?
        var attributes: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeRSA,
            kSecAttrKeySizeInBits: 2048,
            kSecPrivateKeyAttrs: inShared([
                kSecAttrIsPermanent: true,
                kSecAttrApplicationTag: keyTag,
                kSecAttrLabel: label,
                kSecAttrAccessible: accessible,
            ]),
        ]
        #if os(macOS)
        attributes[kSecUseDataProtectionKeychain] = true
        #endif
        guard let key = SecKeyCreateRandomKey(attributes as CFDictionary, &error) else {
            throw failure("key generation", error)
        }
        guard let publicKey = SecKeyCopyPublicKey(key),
              let publicBytes = SecKeyCopyExternalRepresentation(publicKey, &error) as Data? else {
            throw failure("public key export", error)
        }
        var serial = Data(count: 16)
        guard serial.withUnsafeMutableBytes({ SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }) == errSecSuccess else {
            throw BeamOverError("LocalSend: no random serial")
        }
        // LocalSend 1.18 rejects certificates outside their validity, and the device clock must never fall outside it.
        let bridge = LocalSendBridge.shared
        guard let tbs = bridge.tbsCertificate(publicKey: publicBytes, commonName: "BeamOver", serial: serial,
                                              notBeforeEpochSeconds: LocalSendCertificate.shared.RECOMMENDED_NOT_BEFORE,
                                              notAfterEpochSeconds: LocalSendCertificate.shared.RECOMMENDED_NOT_AFTER) else {
            throw BeamOverError("LocalSend: certificate could not be built")
        }
        guard let signature = SecKeyCreateSignature(key, .rsaSignatureMessagePKCS1v15SHA256, tbs as CFData, &error) as Data? else {
            throw failure("signing", error)
        }
        guard let der = bridge.assembleCertificate(tbsCertificate: tbs, signature: signature),
              let certificate = SecCertificateCreateWithData(nil, der as CFData) else {
            throw BeamOverError("LocalSend: certificate not accepted by Security")
        }
        let status = SecItemAdd(inShared([
            kSecClass: kSecClassCertificate,
            kSecValueRef: certificate,
            kSecAttrLabel: label,
            kSecAttrAccessible: accessible,
        ]) as CFDictionary, nil)
        guard status == errSecSuccess else { throw BeamOverError("LocalSend: storing the certificate failed (\(status))") }
        guard let identity = make(certificate: certificate, key: key) else {
            throw BeamOverError("LocalSend: key and certificate do not form an identity")
        }
        return identity
    }

    private static func make(certificate: SecCertificate, key: SecKey) -> LocalSendIdentity? {
        guard let identity = SecIdentityCreate(nil, certificate, key) else { return nil }
        let der = SecCertificateCopyData(certificate) as Data
        return LocalSendIdentity(identity: identity, fingerprint: LocalSendBridge.shared.fingerprint(certificate: der))
    }

    private static func removeStored() {
        SecItemDelete(inShared(keyQuery) as CFDictionary)
        SecItemDelete(inShared(certificateQuery) as CFDictionary)
    }

    private struct KeychainError: Error { let status: OSStatus }

    private static func copyItem<T>(_ query: [CFString: Any]) throws -> T {
        var query = query
        query[kSecReturnRef] = true
        query[kSecMatchLimit] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        guard status == errSecSuccess else { throw KeychainError(status: status) }
        guard let found = item as? T else { throw KeychainError(status: errSecItemNotFound) }
        return found
    }

    private static func failure(_ step: String, _ error: Unmanaged<CFError>?) -> Error {
        let reason = error.map { $0.takeRetainedValue().localizedDescription } ?? "unknown"
        return BeamOverError("LocalSend: \(step) failed: \(reason)")
    }
}

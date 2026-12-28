import Foundation
import CryptoKit
import BeamOverCore

/// The cryptography of the shared core, which can't call CryptoKit itself.
final class CryptoKitProvider: AppleCrypto {
    /// Without it, ids, channels and stream keys of the core crash. Runs once, however often it is called.
    static func install() { _ = installed }
    private static let installed: Void = CryptoBridge.shared.install(crypto: CryptoKitProvider())

    func generateKeyPair() -> AppleKeyPair {
        let key = P256.KeyAgreement.PrivateKey()
        return AppleKeyPair(privateKey: key.rawRepresentation, publicKey: key.publicKey.x963Representation)
    }

    /// Nil also for a point that is not on the curve, which CryptoKit refuses.
    func dh(privateKey: Data, peerPublicKey: Data) -> Data? {
        guard let own = try? P256.KeyAgreement.PrivateKey(rawRepresentation: privateKey),
              let peer = try? P256.KeyAgreement.PublicKey(x963Representation: peerPublicKey),
              let secret = try? own.sharedSecretFromKeyAgreement(with: peer) else { return nil }
        return secret.withUnsafeBytes { Data($0) }
    }

    func seal(key: Data, nonce: Data, aad: Data, plain: Data) -> Data {
        do {
            let box = try AES.GCM.seal(plain, using: SymmetricKey(data: key), nonce: AES.GCM.Nonce(data: nonce), authenticating: aad)
            return box.ciphertext + box.tag
        } catch {
            // Only a key or nonce of the wrong size, which the core never passes; nothing may go out unsealed.
            fatalError("AES-GCM: \(error)")
        }
    }

    func open(key: Data, nonce: Data, aad: Data, sealed: Data) -> Data? {
        guard sealed.count >= RecordCipher.tagSize,
              let nonce = try? AES.GCM.Nonce(data: nonce),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: sealed.dropLast(RecordCipher.tagSize), tag: sealed.suffix(RecordCipher.tagSize))
        else { return nil }
        return try? AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: aad)
    }

    func random(size: Int32) -> Data {
        var data = Data(count: Int(size))
        let status = data.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, $0.count, $0.baseAddress!) }
        guard status == errSecSuccess else { fatalError("No random numbers: \(status)") }
        return data
    }
}

import Foundation
import CryptoKit
import BeamOverCore

/// One direction of a data channel: seals or opens its AES-GCM records (`RecordFormat` in shared/), each with the next nonce.
/// Not thread-safe: one task at a time.
struct RecordCipher {
    static let headerSize = 4
    static let tagSize = 16
    static let maxPlain = 64 * 1024

    private let key: SymmetricKey
    private var count: UInt64 = 0

    init(key: Data) { self.key = SymmetricKey(data: key) }

    /// Appends `plain` to `out` as records of up to `size` bytes.
    mutating func seal(_ plain: Data, upTo size: Int, into out: inout Data) throws {
        var start = plain.startIndex
        while start < plain.endIndex {
            let end = min(start + size, plain.endIndex)
            try append(plain[start..<end], as: .data, to: &out)
            start = end
        }
    }

    /// The last record of a sender that gives up.
    mutating func sealAbort(_ reason: FailureCode) throws -> Data {
        var out = Data()
        try append(Data(reason.wire.utf8), as: .abort, to: &out)
        return out
    }

    mutating func seal(_ control: StreamControl) throws -> Data {
        var out = Data()
        try append(BeamOverBridge.shared.streamControl(control: control), as: .control, to: &out)
        return out
    }

    private mutating func append(_ plain: Data, as kind: RecordKind, to out: inout Data) throws {
        let header = CryptoBridge.shared.recordHeader(plainSize: Int32(plain.count), kind: kind)
        let box = try AES.GCM.seal(plain, using: key, nonce: nextNonce(), authenticating: header)
        out.append(header)
        out.append(box.ciphertext)
        out.append(box.tag)
    }

    /// Nil if the record is not the one that has to come next, or was tampered with.
    mutating func open(header: Data, sealed: Data) -> Data? {
        guard sealed.count > Self.tagSize, let nonce = try? nextNonce(),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: sealed.dropLast(Self.tagSize), tag: sealed.suffix(Self.tagSize))
        else { return nil }
        return try? AES.GCM.open(box, using: key, authenticating: header)
    }

    /// 4 zero bytes and the record's number.
    private mutating func nextNonce() throws -> AES.GCM.Nonce {
        var bytes = Data(count: 4)
        withUnsafeBytes(of: count.bigEndian) { bytes.append(contentsOf: $0) }
        count += 1
        return try AES.GCM.Nonce(data: bytes)
    }
}

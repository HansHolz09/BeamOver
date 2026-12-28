import Foundation
import Network
import Security
import BeamOverCore

enum LocalSendTLS {
    /// Asks the sender for its certificate without requiring one where that is switched on. Any certificate is accepted: it proves only the
    /// fingerprint, never a name.
    static func server(_ identity: LocalSendIdentity) -> NWProtocolTLS.Options {
        let tls = NWProtocolTLS.Options()
        let options = tls.securityProtocolOptions
        if let local = sec_identity_create(identity.identity) { sec_protocol_options_set_local_identity(options, local) }
        sec_protocol_options_set_min_tls_protocol_version(options, .TLSv12)
        sec_protocol_options_add_tls_application_protocol(options, "http/1.1")
        if let requestOptional = setPeerAuthenticationOptional {
            requestOptional(options, true)
            // A resumed session carries no certificate: every connection proves its sender anew.
            sec_protocol_options_set_tls_resumption_enabled(options, false)
            sec_protocol_options_set_verify_block(options, { _, _, complete in complete(true) }, localSendQueue)
        }
        return tls
    }

    /// If not, "Accept Automatically" can't apply to a LocalSend device.
    static var verifiesSenders: Bool { setPeerAuthenticationOptional != nil }

    /// `sec_protocol_options_set_peer_authentication_optional`: exported by Security, but marked unavailable in the SDK. The public
    /// `…_required` locks out senders without a certificate. Only with `BEAMOVER_LOCALSEND_CLIENT_CERTS = YES` (Signing.xcconfig), because
    /// App Review may count the lookup as non-public API.
    private static let setPeerAuthenticationOptional: (@convention(c) (sec_protocol_options_t, Bool) -> Void)? = {
        #if !BEAMOVER_LOCALSEND_CLIENT_CERTS
        return nil
        #else
        // RTLD_DEFAULT: every image loaded in the process.
        guard let symbol = dlsym(UnsafeMutableRawPointer(bitPattern: -2), "sec_protocol_options_set_peer_authentication_optional") else {
            localSendLog.notice("Client certificates can't be requested here")
            return nil
        }
        return unsafeBitCast(symbol, to: (@convention(c) (sec_protocol_options_t, Bool) -> Void).self)
        #endif
    }()

    /// Nil if the client presented no certificate.
    static func clientFingerprint(of connection: NWConnection) -> String? {
        guard let metadata = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else { return nil }
        var leaf: Data?
        sec_protocol_metadata_access_peer_certificate_chain(metadata.securityProtocolMetadata) { certificate in
            if leaf == nil { leaf = SecCertificateCopyData(sec_certificate_copy_ref(certificate).takeRetainedValue()) as Data }
        }
        return leaf.map { LocalSendBridge.shared.fingerprint(certificate: $0) }
    }

    /// Accepts the server's self-signed certificate only if its fingerprint is `pinned`, or any if nothing is (discovery probes).
    static func client(_ identity: LocalSendIdentity, pinned: String?, presented: PresentedFingerprint) -> NWProtocolTLS.Options {
        let tls = NWProtocolTLS.Options()
        let options = tls.securityProtocolOptions
        if let local = sec_identity_create(identity.identity) { sec_protocol_options_set_local_identity(options, local) }
        sec_protocol_options_set_min_tls_protocol_version(options, .TLSv12)
        sec_protocol_options_add_tls_application_protocol(options, "http/1.1")
        // A resumed session skips the verify block: one cached from an unpinned probe would satisfy a pinned send without any check.
        sec_protocol_options_set_tls_resumption_enabled(options, false)
        sec_protocol_options_set_verify_block(options, { _, trust, complete in
            let serverTrust = sec_trust_copy_ref(trust).takeRetainedValue()
            guard let leaf = (SecTrustCopyCertificateChain(serverTrust) as? [SecCertificate])?.first else { return complete(false) }
            let fingerprint = LocalSendBridge.shared.fingerprint(certificate: SecCertificateCopyData(leaf) as Data)
            presented.set(fingerprint)
            complete(pinned.map { LocalSendCertificate.shared.sameFingerprint(a: fingerprint, b: $0) } ?? true)
        }, localSendQueue)
        return tls
    }
}

/// Written by the TLS verify block.
final class PresentedFingerprint: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: String?
    var value: String? { lock.withLock { stored } }
    func set(_ fingerprint: String) { lock.withLock { stored = fingerprint } }
}

import Foundation
import Network
import BeamOverCore

struct LocalSendResponse {
    let status: Int
    let body: Data
    /// Of the certificate the server presented; nil over plain HTTP.
    let fingerprint: String?
}

/// HTTP(S) requests to LocalSend devices, one connection per request.
enum LocalSendClient {
    /// More than any answer but the one to an offer needs.
    static let maxResponseBytes = 1 << 20

    /// `request` is a complete HTTP request, or its beginning when `body` writes the rest. Only connecting is repeated (LocalSend 1.19 drops
    /// connections beyond 8 per device): a receiver refuses a file whose upload broke off once.
    static func exchange(address: String, port: Int32, https: Bool, identity: LocalSendIdentity, pinned: String?,
                         request: Data, connectTimeout: Double, responseTimeout: Double,
                         connectAttempts: Int = 1, maxResponse: Int = maxResponseBytes,
                         body: ((LocalSendStream) async throws -> Void)? = nil) async throws -> LocalSendResponse {
        guard let nwPort = NWEndpoint.Port(rawValue: UInt16(truncatingIfNeeded: port)) else { throw BeamOverError(.invalidPort) }
        var attempt = 1
        while true {
            let presented = PresentedFingerprint()
            let stream = connection(address, nwPort, https: https, identity: identity, pinned: pinned, presented: presented, timeout: connectTimeout)
            defer { stream.close() }
            do {
                try await stream.open(timeout: connectTimeout)
            } catch where attempt < connectAttempts && !(error is CancellationError) && !(error is LocalNetworkDenied) {
                localSendLog.error("No connection to \(address, privacy: .public):\(port) (attempt \(attempt)): \(String(describing: error), privacy: .public)")
                attempt += 1
                try await Task.sleep(for: .milliseconds(300))
                continue
            }
            let (status, content) = try await converse(stream, request: request, responseTimeout: responseTimeout, maxResponse: maxResponse, body: body)
            return LocalSendResponse(status: status, body: content, fingerprint: https ? presented.value : nil)
        }
    }

    private static func connection(_ address: String, _ port: NWEndpoint.Port, https: Bool, identity: LocalSendIdentity, pinned: String?,
                                   presented: PresentedFingerprint, timeout: Double) -> LocalSendStream {
        let tls = https ? LocalSendTLS.client(identity, pinned: pinned, presented: presented) : nil
        let parameters = LocalSendNet.parameters(tls: tls, connectTimeout: max(1, Int(timeout.rounded(.up))))
        // A parsed IPv4 address skips the system resolver: 50 parallel probes given as host names exhaust mDNSResponder on macOS.
        let host = IPv4Address(address).map(NWEndpoint.Host.ipv4) ?? NWEndpoint.Host(address)
        return LocalSendStream(NWConnection(host: host, port: port, using: parameters))
    }

    private static func converse(_ stream: LocalSendStream, request: Data, responseTimeout: Double, maxResponse: Int,
                                 body: ((LocalSendStream) async throws -> Void)?) async throws -> (status: Int, body: Data) {
        do {
            try await stream.write(request)
            if let body { try await body(stream) }
        } catch let error as NWError {
            // A receiver that can't take the file answers and hangs up while the bytes still flow: its answer says more than the broken connection.
            if !Task.isCancelled, let answer = try? await response(stream, timeout: 2, maxBytes: maxResponse) { return answer }
            throw error
        }
        return try await response(stream, timeout: responseTimeout, maxBytes: maxResponse)
    }

    private static func response(_ stream: LocalSendStream, timeout: Double, maxBytes: Int) async throws -> (status: Int, body: Data) {
        guard let reader = try await stream.readHead(idle: timeout), let head = reader.response() else {
            throw BeamOverError(String(localized: "No valid response", comment: "Technical: the other device sent a malformed HTTP response"))
        }
        var content = Data()
        let complete = try await stream.readBody(HttpBody.companion.ofResponse(head: head, requestMethod: "POST"),
                                                 first: reader.remainder(), idle: timeout) { payload in
            if content.count + payload.count > maxBytes { throw BeamOverError(String(localized: "Response too large", comment: "Technical: HTTP response")) }
            content.append(payload)
        }
        guard complete else { throw BeamOverError(String(localized: "Response incomplete", comment: "Technical: HTTP response")) }
        return (Int(head.status), content)
    }
}

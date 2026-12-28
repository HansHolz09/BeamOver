import Foundation
import BeamOverCore

/// An error with a localized `message`. `code`, if any, goes to the peer, which shows its own wording for it.
struct BeamOverError: LocalizedError {
    let message: String
    let code: FailureCode?
    init(_ message: String, code: FailureCode? = nil) { self.message = message; self.code = code }
    init(_ code: FailureCode) { self.init(L10n.text(code), code: code) }
    var errorDescription: String? { message }
}

extension Error {
    var failureCode: FailureCode? {
        switch self {
        case let error as BeamOverError: error.code
        case let error as StreamAborted: error.reason
        case let error as ReceiveInterrupted: error.underlying.failureCode
        default: nil
        }
    }
}

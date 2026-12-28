import Foundation

/// Hands a value through another thread; only for immutable data or objects used on the main actor alone.
struct UncheckedSendable<T>: @unchecked Sendable {
    let value: T
    init(_ value: T) { self.value = value }
}

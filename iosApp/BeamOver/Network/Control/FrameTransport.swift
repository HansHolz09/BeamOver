import Foundation

/// What carries the frames of a control connection: TCP on the LAN, or Bluetooth LE.
@MainActor
protocol FrameTransport: AnyObject {
    /// Returns once a frame can go out.
    func ready(cancellable: Bool, until deadline: Date) async throws
    /// Sends all of `frame`, also from a cancelled task. If it throws, the connection is closed: the peer could not read on after half
    /// a frame.
    func write(_ frame: Data, until deadline: Date) async throws
    func close()
}

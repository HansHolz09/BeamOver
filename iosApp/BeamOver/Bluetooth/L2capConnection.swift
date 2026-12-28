import CoreBluetooth

/// The thread whose run loop serves the streams of all channels: CoreBluetooth's streams are only documented to work in a run loop,
/// and the main one also drives the UI.
private enum StreamLoop {
    private static let loop: CFRunLoop = {
        let ready = DispatchSemaphore(value: 0)
        var loop: CFRunLoop!
        let thread = Thread {
            loop = CFRunLoopGetCurrent()
            // A run loop without any source returns at once; this port keeps it waiting.
            RunLoop.current.add(Port(), forMode: .default)
            ready.signal()
            while true { RunLoop.current.run(mode: .default, before: .distantFuture) }
        }
        thread.name = "dev.hansholz.beamover.l2cap"
        thread.qualityOfService = .userInitiated
        thread.start()
        ready.wait()
        return loop
    }()

    static func perform(_ work: @escaping () -> Void) {
        CFRunLoopPerformBlock(loop, CFRunLoopMode.defaultMode.rawValue, work)
        CFRunLoopWakeUp(loop)
    }
}

final class L2capConnection: NSObject, Conduit, StreamDelegate, @unchecked Sendable {
    let chunkSize = 8 * 1024
    /// Larger ones would take a second each: their bytes count only once the whole record was checked.
    let recordSize = 8 * 1024
    let unsent = 0
    /// Beyond this many unread bytes the stream is left alone, so the channel's flow control slows the sender down.
    private static let highWater = 256 * 1024

    /// Releasing the channel closes its streams.
    private let channel: CBL2CAPChannel
    private let input: InputStream
    private let output: OutputStream

    private let lock = NSLock()
    private var buffer = Data()
    private var reader: (max: Int, pending: Pending<Data>)?
    /// Oldest first.
    private var writes: [(data: Data, offset: Int, done: (Error?) -> Void)] = []
    /// A few chunks wait here, so the channel never runs dry while the next one is on its way.
    private let window = SendWindow(depth: 4)
    /// Buffered bytes can still be read after it.
    private var failure: Error?
    private var closed = false
    /// Streams do not retain their delegate, and events arrive on another thread: the connection keeps itself alive until `close()`,
    /// which every owner must call.
    private var retained: L2capConnection?

    init(_ channel: CBL2CAPChannel) {
        self.channel = channel
        input = channel.inputStream
        output = channel.outputStream
        super.init()
        retained = self
        StreamLoop.perform { [self] in
            for stream in [input, output] as [Stream] {
                stream.delegate = self
                stream.schedule(in: .current, forMode: .default)
                stream.open()
            }
        }
    }

    func send(_ data: Data, idle: Double) async throws {
        try await guardedIO(idle: idle, connectionLost, abort: { [weak self] in self?.close() }) { (pending: Pending<Void>) in
            enqueue(data) { error in pending.finish(error.map { .failure($0) } ?? .success(())) }
        }
    }

    func sendQueued(_ data: Data, idle: Double) async throws {
        try await window.enter(data.count, idle: idle, abort: { [weak self] in self?.close() })
        enqueue(data) { [window] error in window.left(error) }
    }

    func flushQueued(idle: Double) async throws {
        try await window.drain(idle: idle, abort: { [weak self] in self?.close() })
    }

    /// `done` runs exactly once.
    private func enqueue(_ data: Data, done: @escaping (Error?) -> Void) {
        lock.lock()
        if let failure {
            lock.unlock()
            return done(failure)
        }
        writes.append((data, 0, done))
        lock.unlock()
        StreamLoop.perform { [weak self] in self?.flush() }
    }

    func receive(max: Int, idle: Double, _ message: String) async throws -> Data {
        try await guardedIO(idle: idle, message, abort: { [weak self] in self?.close() }) { (pending: Pending<Data>) in
            lock.lock()
            if buffer.isEmpty, let failure {
                lock.unlock()
                pending.finish(.failure(failure))
                return
            }
            reader = (max, pending)
            deliver()
            lock.unlock()
            // Room in the buffer again: bytes the stream held back can come in.
            StreamLoop.perform { [weak self] in self?.fill() }
        }
    }

    func close() {
        lock.lock()
        let first = !closed
        closed = true
        lock.unlock()
        guard first else { return }
        fail(BeamOverError(connectionLost))
        StreamLoop.perform { [self] in
            for stream in [input, output] as [Stream] {
                stream.delegate = nil
                stream.close()
                stream.remove(from: .current, forMode: .default)
            }
            retained = nil
        }
    }

    func stream(_ stream: Stream, handle event: Stream.Event) {
        if event.contains(.hasBytesAvailable) { fill() }
        if event.contains(.hasSpaceAvailable) { flush() }
        if event.contains(.errorOccurred) {
            beamOverLog.error("L2CAP stream failed: \(stream.streamError?.localizedDescription ?? "?", privacy: .public)")
            fail(BeamOverError(connectionLost))
        } else if event.contains(.endEncountered) {
            fail(BeamOverError(connectionLost))
        }
    }

    private func fill() {
        var scratch = [UInt8](repeating: 0, count: 16 * 1024)
        while true {
            lock.lock()
            let full = buffer.count >= Self.highWater || failure != nil
            lock.unlock()
            guard !full, input.hasBytesAvailable else { return }
            let count = input.read(&scratch, maxLength: scratch.count)
            guard count > 0 else {
                fail(BeamOverError(connectionLost)) // 0 = the peer closed the channel
                return
            }
            lock.lock()
            buffer.append(scratch, count: count)
            deliver()
            lock.unlock()
        }
    }

    /// The rest follows on the next hasSpaceAvailable.
    private func flush() {
        lock.lock()
        defer { lock.unlock() }
        guard failure == nil, output.streamStatus == .open else { return }
        while let sending = writes.first {
            guard output.hasSpaceAvailable else { return }
            let written = sending.data.withUnsafeBytes { bytes in
                output.write(bytes.baseAddress!.advanced(by: sending.offset).assumingMemoryBound(to: UInt8.self),
                             maxLength: sending.data.count - sending.offset)
            }
            guard written > 0 else {
                lock.unlock()
                fail(BeamOverError(connectionLost))
                lock.lock()
                return
            }
            writes[0].offset += written
            if writes[0].offset == sending.data.count { writes.removeFirst().done(nil) }
        }
    }

    /// With the lock held.
    private func deliver() {
        guard let waiting = reader, !buffer.isEmpty else { return }
        let chunk = Data(buffer.prefix(waiting.max))
        reader = nil
        if waiting.pending.finish(.success(chunk)) { buffer.removeFirst(chunk.count) }
    }

    /// A reader only waits while the buffer is empty, so nothing received is lost.
    private func fail(_ error: Error) {
        lock.lock()
        guard failure == nil else { lock.unlock(); return }
        failure = error
        let waiting = (reader, writes)
        reader = nil
        writes = []
        lock.unlock()
        waiting.0?.pending.finish(.failure(error))
        waiting.1.forEach { $0.done(error) }
    }
}

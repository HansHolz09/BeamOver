import Foundation

/// macOS guards ~/Downloads with its privacy consent (Files & Folders): the first open of a file in it asks,
/// and waits for the answer.
enum DownloadsAccess {
    /// False only when access is denied: a missing file is for Quick Look to report.
    static func canRead(_ url: URL) async -> Bool {
        await Task.detached(priority: .userInitiated) {
            let file = Darwin.open(url.path, O_RDONLY)
            guard file < 0 else {
                Darwin.close(file)
                return true
            }
            // EPERM: denied by privacy consent; EACCES: plain file permissions.
            return errno != EPERM && errno != EACCES
        }.value
    }
}

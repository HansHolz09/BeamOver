import Foundation
import UniformTypeIdentifiers

enum ProviderFiles {
    /// RTFD and the attributed-string archive conform to public.data, not public.text: counted as files, a
    /// text selection from Notes or Safari on iPad became an unreadable "file".
    private static func isTextual(_ type: UTType) -> Bool {
        type.conforms(to: .text) || type.conforms(to: .url) || type.conforms(to: .rtfd) || type.conforms(to: .flatRTFD)
            || type == RichTextBridge.archivedAttributedString
    }

    /// A text document from Files carries a file name with a known extension, a text selection does not.
    static func isFile(_ provider: NSItemProvider) -> Bool {
        let types = provider.registeredContentTypes
        if types.contains(where: { $0.conforms(to: .fileURL) }) { return true }
        if !types.contains(where: isTextual) { return true }
        if types.contains(where: { $0.conforms(to: .image) || $0.conforms(to: .audiovisualContent) || $0.conforms(to: .pdf) }) { return true }
        guard !types.contains(where: { $0.conforms(to: .url) }), let name = provider.suggestedName else { return false }
        let ext = (name as NSString).pathExtension
        return !ext.isEmpty && UTType(filenameExtension: ext).map { !$0.isDynamic } == true
    }

    struct Unreadable: Error {
        let name: String
        let isFolder: Bool
        let underlying: Error?
    }

    /// The first read of a file, already running.
    enum Begun {
        case url(Pending<URL?>)
        case contents(Pending<(URL, Bool)>)
        case nothing
    }

    /// At once: a drop's items have to begin loading while the drop is being handled.
    static func begin(_ provider: NSItemProvider, into directory: URL) -> Begun {
        let types = provider.registeredContentTypes
        // A file URL keeps the real name. The data flavor of such a provider is a temporary copy named
        // after its type ("MacBinary-Archiv.bin"), often without a suggestedName.
        if types.contains(where: { $0.conforms(to: .fileURL) }) {
            let url = Pending<URL?>()
            _ = provider.loadObject(ofClass: NSURL.self) { value, _ in url.finish(.success(value as? URL)) }
            return .url(url)
        }
        // Access to the original has to outlast the callback, else a copy.
        return contentType(types).map { .contents(represent(provider, $0, inPlace: true, into: directory)) } ?? .nothing
    }

    private static func contentType(_ types: [UTType]) -> UTType? { types.first { $0.conforms(to: .data) && !$0.conforms(to: .url) } }

    nonisolated(nonsending) static func file(from provider: NSItemProvider, into directory: URL) async throws -> OutgoingFile {
        try await file(from: provider, begun: begin(provider, into: directory), into: directory)
    }

    nonisolated(nonsending) static func file(from provider: NSItemProvider, begun: Begun, into directory: URL) async throws -> OutgoingFile {
        var problem: Error = CocoaError(.fileReadUnknown)
        var original: Pending<(URL, Bool)>?
        switch begun {
        case .url(let url):
            do { return try await file(at: url.value(), into: directory) } catch { problem = error }
        case .contents(let contents):
            original = contents
        case .nothing:
            break
        }
        guard let type = contentType(provider.registeredContentTypes) else { throw problem }
        if let file = try? await file(of: original ?? represent(provider, type, inPlace: true, into: directory)) { return file }
        do {
            if let file = try await file(of: represent(provider, type, inPlace: false, into: directory)) { return file }
        } catch where !(problem is Unreadable) { problem = error } catch {}
        throw problem
    }

    /// The file, and whether it is the original rather than a copy.
    private static func represent(_ provider: NSItemProvider, _ type: UTType, inPlace: Bool, into directory: URL) -> Pending<(URL, Bool)> {
        let result = Pending<(URL, Bool)>()
        let suggested = provider.suggestedName
        _ = provider.loadFileRepresentation(for: type, openInPlace: inPlace) { url, original, error in
            guard let url else { result.finish(.failure(error ?? CocoaError(.fileReadUnknown))); return }
            if original, inPlace { result.finish(.success((url, true))); return }
            // The system deletes its copy when this callback returns.
            result.finish(Swift.Result { (try place(url, name: name(of: url, suggested: suggested), into: directory), false) })
        }
        return result
    }

    /// Nil if it was offered in place but is not readable there, or has no name of its own.
    nonisolated(nonsending) private static func file(of contents: Pending<(URL, Bool)>) async throws -> OutgoingFile? {
        let (url, original) = try await contents.value()
        if original { return isMadeUp(url.lastPathComponent) ? nil : readable(url) }
        return OutgoingFile(url: url)
    }

    private static func file(at url: URL?, into directory: URL) throws -> OutgoingFile {
        guard let url, url.isFileURL, !isPrivate(url) else { throw CocoaError(.fileReadNoPermission) }
        if let file = readable(url) { return file }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard (try? url.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory != true else {
            throw Unreadable(name: url.lastPathComponent, isFolder: true, underlying: nil)
        }
        do {
            guard let file = OutgoingFile(url: try place(url, name: url.lastPathComponent, into: directory)) else { throw CocoaError(.fileReadUnknown) }
            return file
        } catch {
            throw Unreadable(name: url.lastPathComponent, isFolder: false, underlying: error)
        }
    }

    /// Whether BeamOver keeps this for itself, like its history. Another app may put any path into a drag or the
    /// share sheet, and BeamOver could read this one.
    static func isPrivate(_ url: URL) -> Bool {
        #if os(iOS)
        let path = url.resolvingSymlinksInPath().path + "/"
        let own = [URL.libraryDirectory, FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: ShareInbox.appGroup)]
        return own.compactMap { $0 }.contains { path.hasPrefix($0.resolvingSymlinksInPath().path + "/") }
        #else
        false  // Not in a sandbox: like in any Mac app, the user's own files are all within reach.
        #endif
    }

    private static func readable(_ url: URL) -> OutgoingFile? {
        guard !isPrivate(url), let file = OutgoingFile(url: url, lease: FileLease.access(to: url)), (try? OpenedFile.check(file, download: false)) != nil else { return nil }
        return file
    }

    /// The system's own name for its copy, as of a picture dragged out of a web page.
    private static func isMadeUp(_ name: String) -> Bool { name.hasPrefix(".com.apple.") || name.hasPrefix("com.apple.Foundation.NSItemProvider") }

    private static func name(of url: URL, suggested: String?) -> String {
        guard let suggested, !suggested.isEmpty, !isMadeUp(suggested) else {
            guard isMadeUp(url.lastPathComponent) else { return url.lastPathComponent }
            let isPicture = UTType(filenameExtension: url.pathExtension)?.conforms(to: .image) == true
            let name = isPicture ? String(localized: "Photo", comment: "Name of a picked photo while it is still loading") : L10n.fileFallbackName
            return url.pathExtension.isEmpty ? name : "\(name).\(url.pathExtension)"
        }
        return suggested.contains(".") ? suggested : suggested + (url.pathExtension.isEmpty ? "" : ".\(url.pathExtension)")
    }

    static func place(_ url: URL, name: String, into directory: URL) throws -> URL {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        #if os(iOS)
        // Copied, a link would lead from BeamOver's own folder to somewhere else.
        guard (try? url.resourceValues(forKeys: [.isSymbolicLinkKey]))?.isSymbolicLink != true else { throw CocoaError(.fileReadNoPermission) }
        #endif
        // A suggested name is another app's text, not a path.
        let name = name.replacingOccurrences(of: "/", with: "_")
        var target = directory.appendingPathComponent(name)
        var n = 2
        while FileManager.default.fileExists(atPath: target.path) {
            let base = (name as NSString).deletingPathExtension
            let ext = (name as NSString).pathExtension
            target = directory.appendingPathComponent(ext.isEmpty ? "\(base) (\(n))" : "\(base) (\(n)).\(ext)")
            n += 1
        }
        try FileManager.default.copyItem(at: url, to: target)
        // A copy of a file locked in the Finder is locked too, and could be neither moved nor removed.
        try? FileManager.default.setAttributes([.immutable: false], ofItemAtPath: target.path)
        return target
    }
}

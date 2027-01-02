import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import UIKit
#else
import AppKit
import SystemConfiguration
#endif

#if os(iOS)
typealias PlatformFont = UIFont
typealias PlatformColor = UIColor
typealias PlatformView = UIView
#else
typealias PlatformFont = NSFont
typealias PlatformColor = NSColor
typealias PlatformView = NSView
#endif

enum DeviceName {
    /// On iOS this needs the user-assigned-device-name entitlement, else it is the model ("iPhone").
    @MainActor static var system: String {
        #if os(iOS)
        UIDevice.current.name
        #else
        SCDynamicStoreCopyComputerName(nil, nil) as String? ?? Host.current().localizedName ?? "Mac"
        #endif
    }

    /// The system's name says no more than what kind of device it is.
    @MainActor static var isGeneric: Bool {
        #if os(iOS) && targetEnvironment(simulator)
        true
        #elseif os(iOS)
        system == UIDevice.current.model
        #else
        false
        #endif
    }

    /// "macOS" is how the official LocalSend app reports itself on a Mac.
    @MainActor static var model: String {
        #if os(iOS)
        UIDevice.current.model
        #else
        "macOS"
        #endif
    }
}

/// While it runs, it receives for the Mac, and BeamOver only finds LocalSend devices and sends to them.
enum OfficialLocalSendApp {
    static let bundleId = "org.localsend.localsendApp"

    static var isRunning: Bool {
        #if os(macOS)
        NSRunningApplication.runningApplications(withBundleIdentifier: bundleId).contains { !$0.isTerminated }
        #else
        false
        #endif
    }
}

@MainActor
enum Pasteboard {
    /// UTType → String or Data, richest first.
    static func write(_ flavors: [(UTType, Any)]) {
        #if os(iOS)
        UIPasteboard.general.setItems([Dictionary(flavors.map { ($0.0.identifier, $0.1) }, uniquingKeysWith: { first, _ in first })])
        #else
        let board = NSPasteboard.general
        board.clearContents()
        let item = NSPasteboardItem()
        for (type, value) in flavors {
            let kind = NSPasteboard.PasteboardType(type.identifier)
            if let string = value as? String { item.setString(string, forType: kind) }
            else if let data = value as? Data { item.setData(data, forType: kind) }
        }
        board.writeObjects([item])
        #endif
    }
}

extension PlatformFont {
    static var body: PlatformFont { preferredFont(forTextStyle: .body) }

    /// Itself if the family lacks them.
    func adding(bold: Bool, italic: Bool) -> PlatformFont {
        #if os(iOS)
        var traits: UIFontDescriptor.SymbolicTraits = []
        if bold { traits.insert(.traitBold) }
        if italic { traits.insert(.traitItalic) }
        return fontDescriptor.withSymbolicTraits(traits).map { UIFont(descriptor: $0, size: pointSize) } ?? self
        #else
        var traits: NSFontDescriptor.SymbolicTraits = []
        if bold { traits.insert(.bold) }
        if italic { traits.insert(.italic) }
        return NSFont(descriptor: fontDescriptor.withSymbolicTraits(traits), size: pointSize) ?? self
        #endif
    }

    var isBold: Bool {
        #if os(iOS)
        fontDescriptor.symbolicTraits.contains(.traitBold)
        #else
        fontDescriptor.symbolicTraits.contains(.bold)
        #endif
    }

    var isItalic: Bool {
        #if os(iOS)
        fontDescriptor.symbolicTraits.contains(.traitItalic)
        #else
        fontDescriptor.symbolicTraits.contains(.italic)
        #endif
    }
}

extension PlatformColor {
    var rgb: (red: CGFloat, green: CGFloat, blue: CGFloat) {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        #if os(iOS)
        getRed(&r, green: &g, blue: &b, alpha: &a)
        #else
        usingColorSpace(.sRGB)?.getRed(&r, green: &g, blue: &b, alpha: &a)
        #endif
        return (r, g, b)
    }
}

extension ImageRenderer {
    @MainActor var pngData: Data? {
        #if os(iOS)
        uiImage?.pngData()
        #else
        cgImage.flatMap { NSBitmapImageRep(cgImage: $0).representation(using: .png, properties: [:]) }
        #endif
    }
}

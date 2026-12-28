import SwiftUI

/// Snapshots come from the window's pixels (what is on screen, Liquid Glass included).
#if os(iOS)
final class DustHostView: UIView {
    var isShowing: Bool { window != nil && UIApplication.shared.applicationState == .active }

    func snapshot(_ rects: [CGRect]) -> [CGImage?]? {
        guard let window, let first = rects.first else { return nil }
        let union = rects.dropFirst().reduce(first) { $0.union($1) }
        let inWindow = convert(union, to: window)
        let format = UIGraphicsImageRendererFormat(for: window.traitCollection)
        format.opaque = false
        let image = UIGraphicsImageRenderer(bounds: inWindow, format: format).image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: false)
        }
        guard let cg = image.cgImage else { return nil }
        return Self.crop(cg, union: union, rects: rects, scale: format.scale)
    }
}

struct DustHost: UIViewRepresentable {
    let stage: DustStage
    func makeUIView(context: Context) -> DustHostView {
        let view = DustHostView()
        view.isUserInteractionEnabled = false
        stage.host = view
        return view
    }
    func updateUIView(_ view: DustHostView, context: Context) { stage.host = view }
}
#else
final class DustHostView: NSView {
    override var isFlipped: Bool { true }
    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    var isShowing: Bool {
        guard let window else { return false }
        return window.isVisible && !window.isMiniaturized && window.occlusionState.contains(.visible)
    }

    func snapshot(_ rects: [CGRect]) -> [CGImage?]? {
        guard let content = window?.contentView, let first = rects.first else { return nil }
        let union = rects.dropFirst().reduce(first) { $0.union($1) }
        let inContent = convert(union, to: content)
        guard let rep = content.bitmapImageRepForCachingDisplay(in: inContent) else { return nil }
        content.cacheDisplay(in: inContent, to: rep)
        guard let cg = rep.cgImage else { return nil }
        return Self.crop(cg, union: union, rects: rects, scale: CGFloat(cg.width) / max(union.width, 1))
    }
}

struct DustHost: NSViewRepresentable {
    let stage: DustStage
    func makeNSView(context: Context) -> DustHostView {
        let view = DustHostView()
        stage.host = view
        return view
    }
    func updateNSView(_ view: DustHostView, context: Context) { stage.host = view }
}
#endif

extension DustHostView {
    fileprivate static func crop(_ image: CGImage, union: CGRect, rects: [CGRect], scale: CGFloat) -> [CGImage?] {
        rects.map { rect in
            let r = CGRect(x: (rect.minX - union.minX) * scale, y: (rect.minY - union.minY) * scale,
                           width: rect.width * scale, height: rect.height * scale).integral
            return image.cropping(to: r)
        }
    }
}

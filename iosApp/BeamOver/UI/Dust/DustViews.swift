import SwiftUI

extension View {
    func dustScope(_ stage: DustStage) -> some View {
        environment(stage).overlay { DustOverlay(stage: stage) }
    }

    func dustItem(_ key: DustKey) -> some View {
        modifier(DustItem(key: key))
    }

    func dustBubble(_ id: String, name: String) -> some View {
        modifier(DustBubble(key: .bubble(id), name: name))
    }
}

private struct DustBubble: ViewModifier {
    let key: DustKey
    let name: String
    @Environment(DustStage.self) private var stage: DustStage?

    func body(content: Content) -> some View {
        content
            .onGeometryChange(for: DustFrame.self) { DustFrame(proxy: $0) } action: { frame in
                stage?.frames[key] = frame
                if case .bubble(let id) = key { stage?.bubbleNames[id] = name }
            }
            .onDisappear {
                stage?.frames[key] = nil
                if case .bubble(let id) = key { stage?.bubbleNames[id] = nil }
            }
    }
}

private struct DustItem: ViewModifier {
    let key: DustKey
    @Environment(DustStage.self) private var stage: DustStage?

    func body(content: Content) -> some View {
        let id: String? = if case .entry(let id) = key { id } else { nil }
        content
            .keyframeAnimator(initialValue: 0.0, trigger: id.map { stage?.pulse($0) ?? 0 } ?? 0) { view, glow in
                view
                    .overlay {
                        if glow > 0 {
                            RoundedRectangle(cornerRadius: DustStage.cornerRadius)
                                .fill(Color.accentColor.opacity(0.10 * glow))
                                .strokeBorder(Color.accentColor.opacity(0.55 * glow), lineWidth: 1.5)
                                .allowsHitTesting(false)
                        }
                    }
            } keyframes: { _ in
                CubicKeyframe(1, duration: 0.22)
                CubicKeyframe(0, duration: 0.7)
            }
            // Hidden, unanimated, while its snapshot turns to dust in the overlay.
            .opacity(stage?.isHidden(key) == true ? 0 : 1)
            .onGeometryChange(for: DustFrame.self) { DustFrame(proxy: $0) } action: { frame in
                stage?.frames[key] = frame
            }
            .onDisappear { stage?.frames[key] = nil }
    }
}

private struct DustOverlay: View {
    let stage: DustStage
    @Environment(\.self) private var environment

    var body: some View {
        ZStack(alignment: .topLeading) {
            DustHost(stage: stage)
            if !stage.runs.isEmpty {
                TimelineView(.animation) { timeline in
                    let now = timeline.date
                    let runs = stage.runs
                    ZStack(alignment: .topLeading) {
                        ForEach(runs) { run in
                            if run.assembling {
                                // Only while the card itself is shown (from the
                                // first landing dust on).
                                if !stage.isHidden(run.key) {
                                    let rect = stage.liveRect(of: run)
                                    DustRevealCover(run: run, t: run.time(at: now))
                                        .frame(width: rect.width, height: rect.height)
                                        .offset(x: rect.minX, y: rect.minY)
                                }
                            } else {
                                DustErodingSnapshot(run: run, t: run.time(at: now))
                                    .frame(width: run.rect.width, height: run.rect.height)
                                    .offset(x: run.rect.minX, y: run.rect.minY)
                            }
                        }
                        Canvas(rendersAsynchronously: true) { ctx, _ in
                            let dot = ctx.resolve(DustImages.dot)
                            let sparkle = ctx.resolve(DustImages.sparkle)
                            for run in runs {
                                if run.assembling {
                                    run.drawAssembling(&ctx, t: run.time(at: now), source: run.source, card: stage.liveRect(of: run),
                                                       dot: dot, sparkle: run.sparkles ? sparkle : nil)
                                } else {
                                    run.draw(&ctx, t: run.time(at: now), source: run.rect, target: stage.target(of: run),
                                             dot: dot, sparkle: run.sparkles ? sparkle : nil)
                                }
                            }
                        }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .onGeometryChange(for: CGPoint.self) { $0.frame(in: .global).origin } action: { stage.overlayOrigin = $0 }
        .onChange(of: environment.colorScheme, initial: true) { stage.environment = environment }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .ignoresSafeArea()
    }
}

private struct DustErodingSnapshot: View {
    let run: DustRun
    let t: Double

    var body: some View {
        Canvas(rendersAsynchronously: true) { ctx, size in
            let rect = CGRect(origin: .zero, size: size)
            let progress = dustRamp(t, run.timing.dissolveStart, run.timing.dissolveEnd)
            if progress >= 1 { return }
            guard let maskImage = run.mask else {
                if t < 0, let snapshot = run.snapshot {
                    ctx.clip(to: Path(roundedRect: rect, cornerRadius: run.cornerRadius))
                    ctx.draw(snapshot, in: rect)
                }
                return
            }
            guard let snapshot = run.snapshot else { return }
            if progress <= 0 {
                ctx.clip(to: Path(roundedRect: rect, cornerRadius: run.cornerRadius))
                ctx.draw(snapshot, in: rect)
                return
            }
            let threshold = max(progress, 1.0 / 255)
            ctx.drawLayer { layer in
                layer.drawLayer { mask in
                    mask.addFilter(.alphaThreshold(min: threshold, color: .white))
                    mask.draw(maskImage, in: rect)
                }
                layer.blendMode = .sourceIn
                layer.draw(snapshot, in: rect)
            }
            ctx.drawLayer { rim in
                rim.opacity = 0.45
                rim.addFilter(.alphaThreshold(min: threshold, max: min(threshold + 0.035, 1),
                                              color: Color(.sRGB, red: 0.93, green: 0.88, blue: 1)))
                rim.draw(maskImage, in: rect)
            }
        }
    }
}

/// The card's own background is translucent over the screen's, so a cell covered in that colour looks like no
/// card at all.
private struct DustRevealCover: View {
    let run: DustRun
    let t: Double

    var body: some View {
        Canvas(rendersAsynchronously: true) { ctx, size in
            guard let mask = run.mask else { return }
            let rect = CGRect(origin: .zero, size: size)
            // A cell shows once its value is above `hide`: reverse erosion order.
            let hide = 1 - dustRamp(t, run.timing.dissolveStart, run.timing.dissolveEnd)
            if hide <= 1.0 / 255 { return }
            ctx.drawLayer { cover in
                cover.addFilter(.alphaThreshold(min: 1.0 / 255, max: hide, color: .screenBackground))
                cover.draw(mask, in: rect)
            }
            // Nothing shows yet, and SwiftUI traps on the empty range 1..<1.
            guard hide < 1 else { return }
            ctx.drawLayer { rim in
                rim.opacity = 0.4
                rim.addFilter(.alphaThreshold(min: hide, max: min(hide + 0.035, 1),
                                              color: Color(.sRGB, red: 0.93, green: 0.88, blue: 1)))
                rim.draw(mask, in: rect)
            }
        }
    }
}

@MainActor
private enum DustImages {
    static let dot = template(size: 12) { ctx, s in ctx.fillEllipse(in: CGRect(x: 0, y: 0, width: s, height: s)) }
    static let sparkle = template(size: 24) { ctx, s in
        let points: [(CGFloat, CGFloat)] = [(0, -1), (0.16, -0.16), (1, 0), (0.16, 0.16), (0, 1), (-0.16, 0.16), (-1, 0), (-0.16, -0.16)]
        let c = s / 2
        ctx.move(to: CGPoint(x: c + points[0].0 * c, y: c + points[0].1 * c))
        for p in points.dropFirst() { ctx.addLine(to: CGPoint(x: c + p.0 * c, y: c + p.1 * c)) }
        ctx.closePath()
        ctx.fillPath()
    }

    private static func template(size: Int, _ draw: (CGContext, CGFloat) -> Void) -> Image {
        guard let ctx = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return Image(systemName: "circle.fill") }
        ctx.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1))
        draw(ctx, CGFloat(size))
        guard let image = ctx.makeImage() else { return Image(systemName: "circle.fill") }
        return Image(decorative: image, scale: 1).renderingMode(.template)
    }
}

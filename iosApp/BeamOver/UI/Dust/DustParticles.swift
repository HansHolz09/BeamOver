//
//  DustParticles.swift
//  BeamOver
//
//  The math of the dust effect: the erosion field, the dithered edge and the seeded particle
//  model, derived from DustDissolve by ismnoiet (DustDissolve.metal, DustDissolveParticles.swift).
//  BeamOver runs the erosion without a Metal shader (see `DustErosion`) and draws the dust with one
//  pre-resolved dot image (see `DustRun.draw`); the stage around it is `DustStage.swift`.
//
//  MIT License
//
//  Copyright (c) 2026 ismnoiet
//
//  Permission is hereby granted, free of charge, to any person obtaining a copy
//  of this software and associated documentation files (the "Software"), to deal
//  in the Software without restriction, including without limitation the rights
//  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
//  copies of the Software, and to permit persons to whom the Software is
//  furnished to do so, subject to the following conditions:
//
//  The above copyright notice and this permission notice shall be included in all
//  copies or substantial portions of the Software.
//
//  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
//  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
//  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
//  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
//  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
//  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
//  SOFTWARE.
//
import CoreGraphics
import Foundation
import SwiftUI

/// 0…~1.05. A cell disappears when the threshold passes its value: a wide card goes from all its edges at once,
/// corners first, its centre last.
func dustField(_ x: Double, _ y: Double) -> Double {
    let dx = (x - 0.5) * 2, dy = (y - 0.5) * 2
    let d = min((dx * dx + dy * dy).squareRoot() / 2.0.squareRoot(), 1)
    let a = sin(x * 17 + y * 6) * 0.5 + sin(x * 7 - y * 13 + 1.7) * 0.35 + sin(y * 21 + x * 3 + 0.6) * 0.25
    return (1 - d) * 0.82 + (a * 0.5 + 0.5) * 0.22
}

private func dustHash(_ px: Double, _ py: Double) -> Double {
    var x = (px * 123.34).truncatingRemainder(dividingBy: 1)
    var y = (py * 456.21).truncatingRemainder(dividingBy: 1)
    let d = x * (x + 45.32) + y * (y + 45.32)
    x += d; y += d
    let v = (x * y).truncatingRemainder(dividingBy: 1)
    return v < 0 ? v + 1 : v
}

/// One cell per pixel, its alpha the progress at which the cell disappears. Drawn through
/// `GraphicsContext.Filter.alphaThreshold(min: progress)` it is the dithered mask of the reference shader,
/// without a Metal shader.
enum DustErosion {
    static let cell: CGFloat = 1.6

    static func mask(size: CGSize, cornerRadius: CGFloat) -> CGImage? {
        let w = max(Int((size.width / cell).rounded(.up)), 1)
        let h = max(Int((size.height / cell).rounded(.up)), 1)
        var alpha = [UInt8](repeating: 0, count: w * h)
        let r = Double(cornerRadius), sw = Double(size.width), sh = Double(size.height)
        for j in 0..<h {
            let py = (Double(j) + 0.5) * Double(cell)
            for i in 0..<w {
                let px = (Double(i) + 0.5) * Double(cell)
                let cx = min(max(px, r), sw - r), cy = min(max(py, r), sh - r)
                if (px - cx) * (px - cx) + (py - cy) * (py - cy) > r * r { continue }
                // Visible while f + 0.05 - 0.1 n ≥ threshold, threshold = -0.06 + 1.2 progress.
                let f = dustField(px / sw, py / sh)
                let v = f + 0.05 - dustHash(Double(i), Double(j)) * 0.10
                let a = min(max((v + 0.06) / 1.2, 2.0 / 255), 1)
                alpha[j * w + i] = UInt8((a * 255).rounded())
            }
        }
        var rgba = [UInt8](repeating: 0, count: w * h * 4)
        for (i, a) in alpha.enumerated() where a > 0 {
            rgba[i * 4] = a; rgba[i * 4 + 1] = a; rgba[i * 4 + 2] = a; rgba[i * 4 + 3] = a
        }
        return rgba.withUnsafeMutableBytes { bytes -> CGImage? in
            guard let context = CGContext(data: bytes.baseAddress, width: w, height: h, bitsPerComponent: 8,
                                          bytesPerRow: w * 4, space: CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
            return context.makeImage()
        }
    }

    static func spawn(_ nx: Double, _ ny: Double, jitter: Double) -> Double {
        min(max((dustField(nx, ny) + jitter + 0.06) / 1.2, 0), 1)
    }
}

struct SplitMix: RandomNumberGenerator {
    var s: UInt64
    mutating func next() -> UInt64 {
        s &+= 0x9E3779B97F4A7C15
        var z = s
        z = (z ^ (z >> 30)) &* 0xBF58476D1CE4E5B9
        z = (z ^ (z >> 27)) &* 0x94D049BB133111EB
        return z ^ (z >> 31)
    }
}

/// Seconds since the run fired.
struct DustTiming {
    var dissolveStart = 0.0
    var dissolveEnd = 0.5
    var flightStart = 0.2
    /// Random extra delay (0…flightStagger) before each dot leaves the cloud.
    var flightStagger = 0.25
    var flightDuration: ClosedRange<Double> = 0.5...0.72

    var end: Double { max(dissolveEnd + 0.05, flightStart + flightStagger) + flightDuration.upperBound + 0.05 }
    /// When the first dots reach the target.
    var arrival: Double { flightStart + flightStagger * 0.4 + flightDuration.lowerBound }

    static let drift = DustTiming()
    /// A little longer, so the arc reads.
    static let flow = DustTiming(dissolveEnd: 0.5, flightStart: 0.28, flightStagger: 0.2, flightDuration: 0.62...0.82)
    /// Run backwards: the dust leaves the sender's bubble from 0 s on, lands from `dissolveStart`, and the
    /// card is revealed until `dissolveEnd`.
    static let assemble = DustTiming(dissolveStart: 0.36, dissolveEnd: 0.95, flightStart: 0, flightStagger: 0, flightDuration: 0.42...0.62)
}

struct DustParticle {
    let nx: Double, ny: Double  // birth position inside the view (0…1)
    let spawn: Double  // moment the cell at this spot is eroded away
    let dx: Double, dy: Double  // slow drift while the cloud hangs
    let flightDelay: Double
    let dur: Double
    let jx: Double, jy: Double  // lateral scatter
    let k: Double  // distance factor for the drift
    let aj: Double  // angle jitter for the drift
    let size: Double
    let red: Double, green: Double, blue: Double
    let twinkle: Double

    static func make(count: Int, seed: UInt64, timing: DustTiming, cornerRadius: Double, size: CGSize,
                     colors: DustColors) -> [DustParticle] {
        var g = SplitMix(s: seed)
        let w = Double(size.width), h = Double(size.height), r = cornerRadius
        var particles: [DustParticle] = []
        particles.reserveCapacity(count)
        var attempts = 0
        while particles.count < count && attempts < count * 4 {
            attempts += 1
            // Of a few candidates the one that stands out most from the card's background wins, so
            // the dust carries the card's text and symbols.
            var best = (nx: 0.0, ny: 0.0, c: (r: 0.0, g: 0.0, b: 0.0), score: -1.0)
            for _ in 0..<2 {
                let nx = Double.random(in: 0...1, using: &g)
                let ny = Double.random(in: 0.03...0.97, using: &g)
                let px = nx * w, py = ny * h
                let cx = min(max(px, r), w - r), cy = min(max(py, r), h - r)
                if (px - cx) * (px - cx) + (py - cy) * (py - cy) > r * r { continue }
                let c = colors.at(nx, ny)
                let score = colors.contrast(c)
                if score > best.score { best = (nx, ny, c, score) }
            }
            guard best.score >= 0 else { continue }
            let c = colors.visible(best.c)
            let p = DustErosion.spawn(best.nx, best.ny, jitter: Double.random(in: -0.05...0.05, using: &g))
            particles.append(DustParticle(
                nx: best.nx, ny: best.ny,
                spawn: timing.dissolveStart + p * (timing.dissolveEnd - timing.dissolveStart),
                dx: Double.random(in: 6...26, using: &g),
                dy: -Double.random(in: 4...22, using: &g),
                flightDelay: Double.random(in: 0...max(timing.flightStagger, 0.0001), using: &g),
                dur: Double.random(in: timing.flightDuration, using: &g),
                jx: Double.random(in: -1...1, using: &g),
                jy: Double.random(in: -1...1, using: &g),
                k: Double.random(in: 0.6...1.4, using: &g),
                aj: Double.random(in: -1...1, using: &g),
                size: Double.random(in: 1.6...3.0, using: &g),
                red: c.r, green: c.g, blue: c.b,
                twinkle: Double.random(in: 0...6.28, using: &g)
            ))
        }
        return particles
    }
}

extension DustParticle {
    /// Each dot lands on its own cell at the moment the reversed erosion reveals it (`spawn` is the landing
    /// time here).
    static func makeAssembling(count: Int, seed: UInt64, timing: DustTiming, cornerRadius: Double, size: CGSize,
                               palette: [(r: Double, g: Double, b: Double)]) -> [DustParticle] {
        var g = SplitMix(s: seed)
        let w = Double(size.width), h = Double(size.height), r = cornerRadius
        var particles: [DustParticle] = []
        particles.reserveCapacity(count)
        var attempts = 0
        while particles.count < count && attempts < count * 3 {
            attempts += 1
            let nx = Double.random(in: 0...1, using: &g)
            let ny = Double.random(in: 0.03...0.97, using: &g)
            let px = nx * w, py = ny * h
            let cx = min(max(px, r), w - r), cy = min(max(py, r), h - r)
            if (px - cx) * (px - cx) + (py - cy) * (py - cy) > r * r { continue }
            // Last eroded (the centre), first back.
            let a = DustErosion.spawn(nx, ny, jitter: Double.random(in: -0.03...0.03, using: &g))
            let land = timing.dissolveStart + (1 - a) * (timing.dissolveEnd - timing.dissolveStart)
            let c = palette.isEmpty ? (r: 0.5, g: 0.5, b: 0.5) : palette[Int.random(in: 0..<palette.count, using: &g)]
            particles.append(DustParticle(
                nx: nx, ny: ny, spawn: land, dx: 0, dy: 0, flightDelay: 0,
                dur: min(Double.random(in: timing.flightDuration, using: &g), land - 0.02),
                jx: Double.random(in: -1...1, using: &g),
                jy: Double.random(in: -1...1, using: &g),
                k: 1,
                aj: Double.random(in: -1...1, using: &g),
                size: Double.random(in: 1.6...3.0, using: &g),
                red: c.r, green: c.g, blue: c.b,
                twinkle: Double.random(in: 0...6.28, using: &g)
            ))
        }
        return particles
    }
}

@inline(__always) func dustRamp(_ t: Double, _ a: Double, _ b: Double) -> Double {
    min(max((t - a) / (b - a), 0), 1)
}
@inline(__always) private func smooth(_ x: Double) -> Double { x * x * (3 - 2 * x) }
@inline(__always) private func easeOut(_ x: Double) -> Double { 1 - pow(1 - x, 3) }
@inline(__always) private func bezier(_ a: Double, _ b: Double, _ c: Double, _ d: Double, _ u: Double) -> Double {
    let m = 1 - u
    return m * m * m * a + 3 * m * m * u * b + 3 * m * u * u * c + u * u * u * d
}

enum DustMotion {
    /// Radians, 0 = right, −π/2 = up.
    case drift(angle: Double, distance: Double)
    case flow
}

extension DustRun {
    /// Every dot is the same pre-resolved template image, tinted by its shading (no path per dot).
    func draw(_ ctx: inout GraphicsContext, t: Double, source c: CGRect, target: CGRect?,
              dot: GraphicsContext.ResolvedImage, sparkle: GraphicsContext.ResolvedImage?) {
        guard t > timing.dissolveStart, t < timing.end else { return }
        let p0x = Double(c.midX), p0y = Double(c.midY)
        // Bowed upwards by a share of its length. Built from both real positions, so it fits any layout
        // and a target that moved while the gap closed.
        var p1x = p0x, p1y = p0y, p2x = p0x, p2y = p0y, p3x = p0x, p3y = p0y
        var tw = 0.0, th = 0.0
        let isFlow: Bool
        if case .flow = motion, let target {
            isFlow = true
            p3x = Double(target.midX); p3y = Double(target.midY)
            tw = Double(target.width); th = Double(target.height)
            let dx = p3x - p0x, dy = p3y - p0y
            let length = max((dx * dx + dy * dy).squareRoot(), 1)
            var nx = -dy / length, ny = dx / length
            if ny > 0 || (ny == 0 && nx < 0) { nx = -nx; ny = -ny }
            let bow = min(length * 0.28, 220)
            p1x = p0x + dx * 0.2 + nx * bow; p1y = p0y + dy * 0.2 + ny * bow
            p2x = p0x + dx * 0.72 + nx * bow * 0.8; p2y = p0y + dy * 0.72 + ny * bow * 0.8
        } else {
            isFlow = false
        }
        let shrink = isFlow ? 1 - 0.3 * smooth(dustRamp(t, timing.flightStart, timing.end)) : 1
        let cw = Double(c.width), ch = Double(c.height), cx = Double(c.minX), cy = Double(c.minY)

        for (i, p) in particles.enumerated() {
            let age = t - p.spawn
            if age < 0 { continue }
            let ownX = cx + p.nx * cw
            let ownY = cy + p.ny * ch
            let drift = easeOut(min(age / 0.5, 1))
            let baseX = ownX + p.dx * drift
            let baseY = ownY + p.dy * drift

            let fs = max(p.spawn + 0.05, timing.flightStart + p.flightDelay)
            let u = dustRamp(t, fs, fs + p.dur)
            let e = smooth(u)

            var x = baseX, y = baseY
            let fadeStart: Double
            switch motion {
            case .flow where isFlow:
                let k = sin(Double.pi * e)
                // Lands spread over the entry rather than in one point.
                let lx = (p.nx - 0.5) * tw * 0.55, ly = (p.ny - 0.5) * th * 0.5
                x = bezier(p0x, p1x, p2x, p3x, e) + (baseX - p0x) * (1 - e) + lx * e + p.jx * 22 * k
                y = bezier(p0y, p1y, p2y, p3y, e) + (baseY - p0y) * (1 - e) + ly * e + p.jy * 22 * k
                fadeStart = 0.86
            case .drift(let angle, let distance):
                let a = angle + p.aj * 0.6
                let dist = distance * p.k
                let wob = p.jy * 14 * sin(Double.pi * e) + sin(e * 7 + p.twinkle) * 4 * e
                x = baseX + cos(a) * dist * e - sin(a) * wob
                y = baseY + sin(a) * dist * e + cos(a) * wob
                fadeStart = 0.35
            case .flow:
                // No target after all: a short drift up.
                let a = -Double.pi / 2 + p.aj * 0.7
                x = baseX + cos(a) * 60 * p.k * e
                y = baseY + sin(a) * 60 * p.k * e
                fadeStart = 0.35
            }

            let twk = 0.82 + 0.18 * sin(t * 16 + p.twinkle)
            let alpha = dustRamp(age, 0, 0.06) * (1 - dustRamp(u, fadeStart, 1)) * twk
            if alpha <= 0.02 { continue }

            let s = p.size * shrink
            var d = dot
            d.shading = .color(.sRGB, red: p.red, green: p.green, blue: p.blue, opacity: alpha)
            ctx.draw(d, in: CGRect(x: x - s / 2, y: y - s / 2, width: s, height: s))

            if let sparkle, i % 45 == 0 {
                let env = max(0, sin(t * 11 + p.twinkle))
                let r = 3 + 6 * env * env
                var star = sparkle
                star.shading = .color(.sRGB, red: 1, green: 1, blue: 1, opacity: alpha * (0.35 + 0.6 * env))
                ctx.draw(star, in: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r))
            }
        }
    }
}

extension DustRun {
    func drawAssembling(_ ctx: inout GraphicsContext, t: Double, source s: CGRect, card c: CGRect,
                        dot: GraphicsContext.ResolvedImage, sparkle: GraphicsContext.ResolvedImage?) {
        guard t >= 0, t < timing.end else { return }
        let p0x = Double(s.midX), p0y = Double(s.midY), p3x = Double(c.midX), p3y = Double(c.midY)
        let dx = p3x - p0x, dy = p3y - p0y
        let length = max((dx * dx + dy * dy).squareRoot(), 1)
        var nx = -dy / length, ny = dx / length
        if ny > 0 || (ny == 0 && nx < 0) { nx = -nx; ny = -ny }
        let bow = min(length * 0.22, 160)
        let p1x = p0x + dx * 0.25 + nx * bow, p1y = p0y + dy * 0.25 + ny * bow
        let p2x = p0x + dx * 0.75 + nx * bow * 0.6, p2y = p0y + dy * 0.75 + ny * bow * 0.6
        let sw = Double(s.width), sh = Double(s.height)
        let cw = Double(c.width), ch = Double(c.height), cx = Double(c.minX), cy = Double(c.minY)

        for (i, p) in particles.enumerated() {
            let depart = p.spawn - p.dur
            if t < depart || t > p.spawn + 0.08 { continue }
            let u = min((t - depart) / p.dur, 1)
            let e = smooth(u)
            // From a spot inside the bubble to the dot's own cell, around the shared arc.
            let fromX = p.jx * sw * 0.28, fromY = p.jy * sh * 0.28
            let toX = cx + p.nx * cw - p3x, toY = cy + p.ny * ch - p3y
            let wob = p.aj * 16 * sin(Double.pi * e)
            let x = bezier(p0x, p1x, p2x, p3x, e) + fromX * (1 - e) + toX * e + nx * wob
            let y = bezier(p0y, p1y, p2y, p3y, e) + fromY * (1 - e) + toY * e + ny * wob
            let twk = 0.82 + 0.18 * sin(t * 16 + p.twinkle)
            let alpha = dustRamp(u, 0, 0.15) * (1 - dustRamp(t, p.spawn, p.spawn + 0.08)) * twk
            if alpha <= 0.02 { continue }
            let size = p.size * (0.75 + 0.25 * e)
            var d = dot
            d.shading = .color(.sRGB, red: p.red, green: p.green, blue: p.blue, opacity: alpha)
            ctx.draw(d, in: CGRect(x: x - size / 2, y: y - size / 2, width: size, height: size))
            if let sparkle, i % 45 == 0 {
                let env = max(0, sin(t * 11 + p.twinkle))
                let r = 3 + 6 * env * env
                var star = sparkle
                star.shading = .color(.sRGB, red: 1, green: 1, blue: 1, opacity: alpha * (0.35 + 0.6 * env))
                ctx.draw(star, in: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r))
            }
        }
    }
}

import CoreGraphics

struct DustColors {
    private var pixels: [UInt8] = []
    private var width = 0, height = 0
    /// Just inside the card's top edge.
    private var background: (r: Double, g: Double, b: Double) = (0.5, 0.5, 0.5)

    init(_ image: CGImage) {
        let w = min(image.width, 160)
        let h = max(Int(Double(image.height) * Double(w) / Double(max(image.width, 1))), 1)
        var data = [UInt8](repeating: 0, count: w * h * 4)
        let drawn = data.withUnsafeMutableBytes { bytes -> Bool in
            guard let ctx = CGContext(data: bytes.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                                      space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
            ctx.interpolationQuality = .low
            ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
            return true
        }
        guard drawn else { return }
        pixels = data; width = w; height = h
        background = at(0.5, 0.04)
    }

    func at(_ nx: Double, _ ny: Double) -> (r: Double, g: Double, b: Double) {
        guard width > 0 else { return (0.5, 0.5, 0.5) }
        let x = min(max(Int(nx * Double(width)), 0), width - 1)
        let y = min(max(Int(ny * Double(height)), 0), height - 1)
        let i = (y * width + x) * 4
        let a = max(Double(pixels[i + 3]) / 255, 0.001)
        return (min(Double(pixels[i]) / 255 / a, 1), min(Double(pixels[i + 1]) / 255 / a, 1), min(Double(pixels[i + 2]) / 255 / a, 1))
    }

    func contrast(_ c: (r: Double, g: Double, b: Double)) -> Double {
        abs(c.r - background.r) + abs(c.g - background.g) + abs(c.b - background.b)
    }

    /// Dots in the background's own colour would vanish against the screen.
    func visible(_ c: (r: Double, g: Double, b: Double)) -> (r: Double, g: Double, b: Double) {
        guard contrast(c) < 0.25 else { return c }
        let light = 0.299 * background.r + 0.587 * background.g + 0.114 * background.b > 0.5
        let shift = light ? -0.22 : 0.22
        return (min(max(c.r + shift, 0), 1), min(max(c.g + shift, 0), 1), min(max(c.b + shift, 0), 1))
    }
}

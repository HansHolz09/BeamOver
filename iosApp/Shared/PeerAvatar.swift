import SwiftUI
import BeamOverCore

private let palettes: [[Color]] = [
    [Color(red: 0.18, green: 0.83, blue: 0.71), Color(red: 0.03, green: 0.52, blue: 0.58)],
    [Color(red: 1.0, green: 0.48, blue: 0.35), Color(red: 1.0, green: 0.24, blue: 0.50)],
    [Color(red: 0.13, green: 0.76, blue: 0.64), Color(red: 0.11, green: 0.55, blue: 0.85)],
    [Color(red: 1.0, green: 0.69, blue: 0.24), Color(red: 1.0, green: 0.42, blue: 0.24)],
    [Color(red: 0.56, green: 0.30, blue: 1.0), Color(red: 0.82, green: 0.30, blue: 1.0)],
    [Color(red: 0.30, green: 0.76, blue: 0.42), Color(red: 0.12, green: 0.65, blue: 0.60)],
]

/// Same hash as on Android (Java String.hashCode), so a device gets the same colors everywhere.
private func palette(for name: String) -> [Color] {
    var hash: Int32 = 0
    for unit in name.utf16 { hash = hash &* 31 &+ Int32(unit) }
    return palettes[Int(hash & 0x7fffffff) % palettes.count]
}

private func initialsColor(for colors: [Color]) -> Color {
    let (r, g, b) = PlatformColor(colors[0]).rgb
    func lin(_ c: CGFloat) -> CGFloat { c <= 0.03928 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4) }
    let luminance = 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    return luminance > 0.45 ? Color(red: 0, green: 0.125, blue: 0.11) : .white
}

private func initials(_ name: String) -> String {
    let words = name.split(whereSeparator: { " -_’'".contains($0) })
    switch words.count {
    case 0: return "?"
    case 1: return String(words[0].prefix(2)).uppercased()
    default: return "\(words[0].prefix(1))\(words[1].prefix(1))".uppercased()
    }
}

struct PeerAvatar: View {
    let name: String
    var size: CGFloat = 64
    var font: Font = .title2.weight(.semibold)

    var body: some View {
        let colors = palette(for: name)
        Circle()
            .fill(LinearGradient(colors: colors, startPoint: .topLeading, endPoint: .bottomTrailing))
            .frame(width: size, height: size)
            .overlay {
                Text(initials(name))
                    .font(font)
                    .foregroundStyle(initialsColor(for: colors))
            }
    }
}

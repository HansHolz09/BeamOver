import SwiftUI
import BeamOverCore

/// On a device bubble's corner: what kind of device it is, or that it is reached over LocalSend.
enum DeviceBadge: View {
    case device(symbol: String)
    case localSend

    /// Nil while neither is known.
    init?(platform: Platform?, kind: DeviceKind?) {
        switch kind {
        case .computer?: self = .device(symbol: "laptopcomputer")
        case .tablet?: self = .device(symbol: platform == .android ? "ipad.landscape" : "ipad")
        default:
            guard let platform else { return nil }
            self = .device(symbol: platform == .android ? "candybarphone" : "iphone")
        }
    }

    var body: some View {
        Group {
            switch self {
            case .device(let symbol): Image(systemName: symbol)
            case .localSend:
                Image(.localSendLogo)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 15, height: 15)
                    .accessibilityLabel(Text("LocalSend device"))
            }
        }
        .font(.system(size: 11, weight: .semibold))
        .frame(width: 24, height: 24)
        .background(.thickMaterial, in: .circle)
    }
}

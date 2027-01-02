import SwiftUI

struct Toast: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.subheadline.weight(.medium))
            .accessibilityAddTraits(.isStaticText)
            .padding(.horizontal, 18).padding(.vertical, 12)
            .glassBackground(in: .capsule)
    }
}

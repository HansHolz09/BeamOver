import SwiftUI

/// The six digits both users can compare. VoiceOver reads them one by one.
struct CodeText: View {
    let check: PeerCheck

    var body: some View {
        Text(L10n.code(check.code))
            .monospacedDigit()
            .accessibilityLabel(L10n.code(check.code, spoken: true))
    }
}

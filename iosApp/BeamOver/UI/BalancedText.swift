import SwiftUI

/// Where it needs several lines, they are about equally long instead of leaving a last word alone.
struct BalancedText: View {
    let text: String

    var body: some View {
        BalancedLines {
            Text(verbatim: text)
            // So that no line gets narrower than a word, which would then be broken.
            ForEach(Array(words.enumerated()), id: \.offset) { Text(verbatim: $0.element).hidden() }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: text))
        .accessibilityAddTraits(.isStaticText)
    }

    /// Not by spaces, as Japanese and Chinese have none.
    private var words: [String] {
        var words: [String] = []
        text.enumerateSubstrings(in: text.startIndex..., options: .byWords) { word, _, _, _ in
            if let word { words.append(word) }
        }
        return words
    }
}

/// The first subview at the smallest width that takes no more lines than the whole width.
private struct BalancedLines: Layout {
    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let text = subviews.first else { return .zero }
        let full = text.sizeThatFits(ProposedViewSize(width: proposal.width, height: nil))
        guard text.sizeThatFits(.unspecified).height < full.height else { return full }
        var tooNarrow = subviews.dropFirst().map { $0.sizeThatFits(.unspecified).width }.max() ?? 0
        var fits = full.width
        while fits - tooNarrow > 2 {
            let width = (tooNarrow + fits) / 2
            if text.sizeThatFits(ProposedViewSize(width: width, height: nil)).height > full.height { tooNarrow = width } else { fits = width }
        }
        return CGSize(width: fits.rounded(.up), height: full.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
        for word in subviews.dropFirst() { word.place(at: bounds.origin, proposal: .unspecified) }
    }
}

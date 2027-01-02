import SwiftUI
import UniformTypeIdentifiers

struct ShareContentPreview: View {
    let content: ShareContent

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            switch content {
            case .text(let attributed, let plain, _):
                HStack {
                    Label("Text", systemImage: "text.alignleft")
                    Spacer()
                    Text("\(plain.count) characters", comment: "Length of the shared text")
                        .monospacedDigit()
                }
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(.secondary)
                TextPreview(text: attributed)
            case .files(let files):
                Label { Text(verbatim: L10n.files(files.count)) } icon: { Image(systemName: "doc.on.doc") }
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.secondary)
                ForEach(files.prefix(3)) { file in
                    HStack(spacing: 12) {
                        Image(systemName: symbol(for: file))
                            .font(.title3)
                            .foregroundStyle(.tint)
                            .frame(width: 28)
                        Text(file.name).lineLimit(1).truncationMode(.middle)
                        Spacer(minLength: 8)
                        if file.problem != nil {
                            Image(systemName: "exclamationmark.triangle").foregroundStyle(.red)
                        } else {
                            Text(L10n.bytes(file.size))
                                .font(.footnote.monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                if files.count > 3 {
                    let total = files.reduce(Int64(0)) { $0 + $1.size }
                    let more = String(localized: "and \(files.count - 3) more", comment: "Shared files not listed in the preview")
                    let size = String(localized: "\(L10n.bytes(total)) in total", comment: "%@ is a size like 40 MB")
                    Text(verbatim: "\(more) · \(size)")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .padding(16)
        .background(Color.cardBackground, in: .rect(cornerRadius: Corner.card))
    }

    private func symbol(for file: OutgoingFile) -> String {
        guard let type = file.mime.flatMap({ UTType(mimeType: $0) }) else { return "doc" }
        if type.conforms(to: .image) { return "photo" }
        if type.conforms(to: .audiovisualContent) { return type.conforms(to: .audio) ? "waveform" : "film" }
        if type.conforms(to: .pdf) { return "doc.richtext" }
        if type.conforms(to: .archive) { return "doc.zipper" }
        return "doc"
    }
}

private struct TextPreview: View {
    let text: AttributedString
    #if os(iOS)
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    /// Lower with the phone lying down: the devices stay in view.
    private var maxHeight: CGFloat { verticalSizeClass == .compact ? 110 : 220 }
    #else
    private let maxHeight: CGFloat = 220
    #endif
    @State private var height: CGFloat = 0

    var body: some View {
        ScrollView {
            Text(text)
                .frame(maxWidth: .infinity, alignment: .leading)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        }
        .frame(height: min(height, maxHeight))
        .scrollBounceBehavior(.basedOnSize)
        .scrollIndicatorsFlash(onAppear: true)
    }
}

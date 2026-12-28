import SwiftUI

#if os(iOS)
struct LicensesView: View {
    var body: some View {
        List(LicenseNotices.works) { work in
            NavigationLink {
                LicenseText(work: work)
                    .background(Color.screenBackground)
                    .navigationTitle(Text(verbatim: work.title))
                    .navigationBarTitleDisplayMode(.inline)
            } label: {
                LicenseRow(work: work)
            }
        }
        .navigationTitle(Text(L10n.licenses))
        .navigationBarTitleDisplayMode(.inline)
    }
}
#else
struct LicensesSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var selection = LicenseNotices.works.first?.id

    var body: some View {
        VStack(spacing: 0) {
            Text(L10n.licenses)
                .font(.headline)
                .padding(.vertical, 16)
            Divider()
            HStack(spacing: 0) {
                List(LicenseNotices.works, selection: $selection) { LicenseRow(work: $0) }
                    .frame(width: 210)
                Divider()
                if let work = LicenseNotices.works.first(where: { $0.id == selection }) {
                    // A new one each time, so that it starts at the top.
                    LicenseText(work: work).id(work.id)
                } else {
                    Color.clear
                }
            }
            Divider()
            HStack {
                Spacer()
                Button(role: .confirm) { dismiss() }
                    .keyboardShortcut(.defaultAction)
            }
            .padding(12)
        }
        .frame(width: 680, height: 480)
    }
}
#endif

private struct LicenseRow: View {
    let work: LicenseNotices.Work

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(verbatim: work.title)
            Text(verbatim: work.license)
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .padding(.vertical, 2)
        .accessibilityElement(children: .combine)
    }
}

private struct LicenseText: View {
    let work: LicenseNotices.Work

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 10) {
                heading(work.title)
                paragraphs(work.notice)
                heading(work.license).padding(.top, 14)
                paragraphs(work.licenseText)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .textSelection(.enabled)
            .padding(20)
        }
    }

    private func heading(_ text: String) -> some View {
        Text(verbatim: text)
            .font(.headline)
            .accessibilityAddTraits(.isHeader)
    }

    private func paragraphs(_ paragraphs: [AttributedString]) -> some View {
        ForEach(Array(paragraphs.enumerated()), id: \.element) { Text($0.element) }
            .font(.footnote)
            .foregroundStyle(.secondary)
    }
}

import SwiftUI

struct TextDetailSheet: View {
    let item: ReceivedItem
    let onEdit: () -> Void
    @Environment(\.dismiss) private var dismiss

    private var title: Text {
        Text("From \(item.from)", comment: "Title of a received text; %@ is the sender's device name")
    }

    private var text: some View {
        Text(RenderedText.of(item))
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func copy(formatted: Bool) {
        RichTextBridge.copy(plain: item.plain ?? "", html: formatted ? item.html : nil)
        Feedback.notify(.tick)
        dismiss()
    }

    #if os(macOS)
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            title
                .font(.headline)
                .padding(.horizontal, 20)
                .padding(.top, 18)
                .padding(.bottom, 10)
            ScrollView {
                text.padding(.horizontal, 20).padding(.bottom, 12)
            }
            HStack(spacing: 8) {
                Button("Edit & Send On") { onEdit(); dismiss() }
                Spacer(minLength: 12)
                if item.html != nil {
                    Button("Without Formatting") { copy(formatted: false) }
                }
                Button("Close", role: .cancel) { dismiss() }
                    .keyboardShortcut(.cancelAction)
                Button("Copy") { copy(formatted: true) }
                    .buttonStyle(.prominent)
                    .keyboardShortcut(.defaultAction)
            }
            .padding(20)
        }
        .frame(minWidth: 460, idealWidth: 520, minHeight: 280, idealHeight: 380)
    }
    #else
    var body: some View {
        NavigationStack {
            ScrollView {
                text.padding(20)
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close", systemImage: "xmark") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button("Edit", systemImage: "square.and.pencil") { onEdit(); dismiss() }
                }
            }
            .safeAreaInset(edge: .bottom) {
                HStack(spacing: 10) {
                    Button { copy(formatted: true) } label: {
                        Label("Copy", systemImage: "doc.on.doc").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.prominent)
                    if item.html != nil {
                        Button { copy(formatted: false) } label: {
                            Text("Without Formatting").frame(maxWidth: .infinity).lineLimit(1).minimumScaleFactor(0.8)
                        }
                        .glassButton()
                    }
                }
                .controlSize(.large)
                .padding(.horizontal, 20)
                .padding(.bottom, 8)
                .bottomBar()
            }
        }
        .presentationDetents([.medium, .large])
    }
    #endif
}

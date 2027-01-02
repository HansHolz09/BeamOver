import SwiftUI

/// Shown as `.equatable()`: otherwise the whole history is evaluated with every letter typed in the composer.
struct ReceivedCard: View, Equatable {
    let item: ReceivedItem
    let onEdit: () -> Void
    let onPreview: (URL) -> Void
    /// Without it the row presents the text itself, and the sheet goes when the row does.
    var onShow: (() -> Void)?
    let onDelete: () -> Void

    @State private var showFull = false
    /// Read so that the time is written anew when one of them changes: `==` doesn't know them.
    @Environment(\.timeZone) private var timeZone
    @Environment(\.locale) private var locale

    nonisolated static func == (a: Self, b: Self) -> Bool { a.item == b.item }

    private func show() {
        if let onShow { onShow() } else { showFull = true }
    }

    private var time: String {
        _ = (timeZone, locale)
        return item.time.formatted(date: .omitted, time: .shortened)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                HStack {
                    Image(systemName: item.isText ? "text.alignleft" : "arrow.down.doc")
                        .foregroundStyle(.tint)
                    Text(verbatim: "\(item.from) · \(time)")
                        .font(.footnote).foregroundStyle(.secondary)
                    Spacer()
                }
                .frame(minHeight: 28)
                .contentShape(.rect)
                .dragsOut(item)
                #if os(macOS)
                actions
                #else
                Menu {
                    if item.isText {
                        Button("Edit & Send On", systemImage: "square.and.pencil", action: onEdit)
                    }
                    Button("Delete", systemImage: "trash", role: .destructive, action: onDelete)
                } label: {
                    Image(systemName: "ellipsis").frame(width: 28, height: 28)
                        // A finger-sized target around the small symbol, without moving
                        // the header's text.
                        .contentShape(.rect.inset(by: -8))
                }
                .accessibilityLabel(Text("More"))
                .foregroundStyle(.secondary)
                #endif
            }
            if item.isText {
                Text(RenderedText.of(item, lines: 6))
                    .lineLimit(6)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(.rect)
                    .onTapGesture { show() }
                    .dragsOut(item)
                    // Cut after six lines: VoiceOver gets the tap as the text's action.
                    .accessibilityAddTraits(.isButton)
                    .accessibilityHint(Text("Shows the whole text"))
                    .accessibilityAction { show() }
                    #if os(macOS)
                    .contextMenu {
                        Button("Copy", systemImage: "doc.on.doc") { RichTextBridge.copy(plain: item.plain ?? "", html: item.html) }
                        if item.html != nil {
                            Button("Without Formatting") { RichTextBridge.copy(plain: item.plain ?? "", html: nil) }
                        }
                        Button("Edit & Send On", systemImage: "square.and.pencil", action: onEdit)
                    }
                    #endif
                HStack(spacing: 8) {
                    Button {
                        RichTextBridge.copy(plain: item.plain ?? "", html: item.html)
                        Feedback.notify(.tick)
                    } label: {
                        Label("Copy", systemImage: "doc.on.doc").evenLabel()
                    }
                    .buttonStyle(.prominent)
                    if item.html != nil {
                        Button {
                            RichTextBridge.copy(plain: item.plain ?? "", html: nil)
                            Feedback.notify(.tick)
                        } label: {
                            Text("Without Formatting").evenLabel()
                        }
                        .glassButton()
                    }
                }
                .font(.subheadline)
            } else {
                ForEach(item.files, id: \.path) { file in
                    HStack(spacing: 12) {
                        // One element for VoiceOver, with the row's tap as its action;
                        // the buttons beside it stay separate.
                        HStack(spacing: 12) {
                            Image(systemName: symbol(for: file.mime)).font(.title3).foregroundStyle(.tint).frame(width: 30)
                                .accessibilityHidden(true)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(file.name).lineLimit(1).truncationMode(.middle)
                                Text(L10n.bytes(file.size)).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        .accessibilityElement(children: .combine)
                        .accessibilityAddTraits(.isButton)
                        .accessibilityHint(Text("Shows a preview"))
                        .accessibilityAction { onPreview(file.url) }
                        Spacer(minLength: 0)
                        #if os(macOS)
                        Button { FileActions.reveal([file.url]) } label: { Image(systemName: "folder") }
                            .buttonStyle(.borderless)
                            .accessibilityLabel(Text("Show in Finder"))
                            .help(Text("Show in Finder"))
                        #endif
                        ShareLink(item: file.url) { Image(systemName: "square.and.arrow.up") }
                            #if os(macOS)
                            .buttonStyle(.borderless)
                            #endif
                    }
                    .contentShape(.rect)
                    .onTapGesture { onPreview(file.url) }
                    #if os(macOS)
                    .contextMenu {
                        Button("Open", systemImage: "arrow.up.forward.app") { FileActions.open(file.url) }
                        Button("Quick Look", systemImage: "eye") { onPreview(file.url) }
                        Button("Show in Finder", systemImage: "folder") { FileActions.reveal([file.url]) }
                    }
                    #endif
                    .dragsOut(file)
                }
            }
        }
        .padding(16)
        .background(Color.cardBackground, in: .rect(cornerRadius: Corner.card))
        .sheet(isPresented: $showFull) { TextDetailSheet(item: item, onEdit: { showFull = false; onEdit() }) }
    }
}

#if os(macOS)
extension ReceivedCard {
    @ViewBuilder
    fileprivate var actions: some View {
        if item.isText {
            Menu {
                Button("Edit & Send On", systemImage: "square.and.pencil", action: onEdit)
                Divider()
                Button("Delete", systemImage: "trash", role: .destructive, action: onDelete)
            } label: {
                Image(systemName: "ellipsis")
            }
            .menuStyle(.button)
            .buttonStyle(.borderless)
            .menuIndicator(.hidden)
            .fixedSize()
            .foregroundStyle(.secondary)
            .help(Text("More"))
        } else {
            Button("Delete", systemImage: "trash", role: .destructive, action: onDelete)
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .foregroundStyle(.secondary)
                .help(Text("Delete"))
        }
    }
}
#endif

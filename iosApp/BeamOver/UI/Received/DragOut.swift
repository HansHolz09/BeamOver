import SwiftUI
import UniformTypeIdentifiers

extension ReceivedFile {
    #if os(iOS)
    /// As the file's contents: a URL would be of no use to another app, which can't read it. Nil if the file is gone.
    var dragProvider: NSItemProvider? {
        guard FileManager.default.fileExists(atPath: url.path), let provider = NSItemProvider(contentsOf: url) else { return nil }
        provider.suggestedName = name
        return provider.fromHistory
    }
    #endif
}

extension ReceivedItem {
    var textDragProvider: NSItemProvider { RichTextBridge.provider(plain: plain ?? "", html: html).fromHistory }
}

extension UTType {
    /// Marks what comes from BeamOver's own history, for BeamOver only.
    static let fromHistory = UTType(exportedAs: "dev.hansholz.beamover.received-item")
}

private extension NSItemProvider {
    var fromHistory: NSItemProvider {
        registerDataRepresentation(for: .fromHistory, visibility: .ownProcess) { done in
            done(Data(), nil)
            return nil
        }
        return self
    }
}

extension View {
    /// Dragging this view takes one file along.
    func dragsOut(_ file: ReceivedFile) -> some View {
        #if os(iOS)
        onDrag { file.dragProvider ?? NSItemProvider() } preview: {
            DragLabel(file)
        }
        #else
        draggable(file.url)
        #endif
    }

    /// Dragging this view takes the whole entry along, all its files together.
    @ViewBuilder
    func dragsOut(_ item: ReceivedItem) -> some View {
        if item.isText {
            onDrag { item.textDragProvider } preview: {
                DragLabel(text: item.plain ?? "")
            }
        } else {
            #if os(iOS)
            overlay { DragHandle(item: item).accessibilityHidden(true) }
            #else
            modifier(DragsFiles(urls: item.files.map(\.url)))
            #endif
        }
    }
}

/// What moves along under the finger or the pointer.
private struct DragLabel: View {
    let symbol: String
    let text: String

    init(_ file: ReceivedFile) {
        symbol = BeamOver.symbol(for: file.mime)
        text = file.name.count > 30 ? "\(file.name.prefix(18))…\(file.name.suffix(10))" : file.name
    }

    init(text: String) {
        symbol = "text.alignleft"
        let line = text.split(whereSeparator: \.isNewline).first ?? ""
        self.text = line.count > 30 ? "\(line.prefix(30))…" : String(line)
    }

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: symbol).foregroundStyle(.tint)
            Text(text).lineLimit(1)
        }
        .font(.subheadline)
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .fixedSize()
        .background(Color.cardBackground, in: .rect(cornerRadius: 14))
    }
}

#if os(iOS)
/// SwiftUI's `onDrag` gives one item, and its drag containers only types known when compiling, so other apps
/// would get a photo as plain data.
private struct DragHandle: UIViewRepresentable {
    let item: ReceivedItem

    func makeCoordinator() -> Coordinator { Coordinator(item) }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        let drag = UIDragInteraction(delegate: context.coordinator)
        drag.isEnabled = true  // off by default on iPhone
        view.addInteraction(drag)
        return view
    }

    func updateUIView(_ view: UIView, context: Context) { context.coordinator.item = item }

    final class Coordinator: NSObject, UIDragInteractionDelegate {
        var item: ReceivedItem
        init(_ item: ReceivedItem) { self.item = item }

        /// Without those the session already has: a second tap would add the files again.
        private func items(for session: any UIDragSession) -> [UIDragItem] {
            let taken = session.items.compactMap { $0.localObject as? String }
            return item.files.filter { !taken.contains($0.path) }.compactMap { file in
                file.dragProvider.map { provider in
                    let dragItem = UIDragItem(itemProvider: provider)
                    dragItem.localObject = file.path
                    return dragItem
                }
            }
        }

        func dragInteraction(_ interaction: UIDragInteraction, itemsForBeginning session: any UIDragSession) -> [UIDragItem] { items(for: session) }

        func dragInteraction(_ interaction: UIDragInteraction, itemsForAddingTo session: any UIDragSession, withTouchAt point: CGPoint) -> [UIDragItem] { items(for: session) }

        /// The handle itself shows nothing.
        func dragInteraction(_ interaction: UIDragInteraction, previewForLifting dragItem: UIDragItem, session: any UIDragSession) -> UITargetedDragPreview? {
            guard let view = interaction.view, view.window != nil else { return nil }
            guard let file = item.files.first(where: { $0.path == dragItem.localObject as? String }) else { return nil }
            // As an image: the system takes the preview before a hosted view has drawn its text.
            let renderer = ImageRenderer(content: DragLabel(file).tint(Color(.accent)).environment(\.colorScheme, view.traitCollection.userInterfaceStyle == .dark ? .dark : .light))
            renderer.scale = view.traitCollection.displayScale
            let picture = UIImageView(image: renderer.uiImage)
            let parameters = UIDragPreviewParameters()
            parameters.backgroundColor = .secondarySystemGroupedBackground
            parameters.visiblePath = UIBezierPath(roundedRect: picture.bounds, cornerRadius: 14)
            let target = UIDragPreviewTarget(container: view, center: CGPoint(x: min(view.bounds.midX, picture.bounds.midX), y: view.bounds.midY))
            return UITargetedDragPreview(view: picture, parameters: parameters, target: target)
        }
    }
}
#else
private struct DragsFiles: ViewModifier {
    let urls: [URL]
    @Namespace private var container

    func body(content: Content) -> some View {
        if let first = urls.first {
            content
                .contentShape(.rect)
                .draggable(containerItemID: first, containerNamespace: container)
                .dragContainer(for: URL.self, itemID: \.self, in: container) { (_: [URL]) in
                    urls.filter { FileManager.default.fileExists(atPath: $0.path) }
                }
        } else {
            content
        }
    }
}
#endif

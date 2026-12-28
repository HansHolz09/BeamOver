import Foundation
import Observation

/// Outlives the window, so a drop onto the menu bar icon lands there too.
@MainActor
@Observable
final class MenuBarDraft {
    var quickText = ""
    var files: [OutgoingFile] = []
    var hint: String?

    /// Files win over text, as everywhere in BeamOver.
    func take(_ drop: DropContent) {
        if !drop.files.isEmpty {
            files = drop.files
        } else if let text = drop.text {
            files = []
            quickText = String(text.characters)
        }
    }
}

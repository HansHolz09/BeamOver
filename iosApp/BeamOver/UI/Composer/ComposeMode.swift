import Foundation

enum ComposeMode: Hashable {
    case text, files

    static let textFirstKey = "textFirst"

    static var first: ComposeMode { UserDefaults.standard.bool(forKey: textFirstKey) ? .text : .files }
}

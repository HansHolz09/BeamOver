import SwiftUI

/// Constrains whatever the editor takes in (typing, shortcuts, pasting, drag and drop) to what BeamOver sends.
enum BeamOverTextFormatting {
    /// Resolved without the user's Bold Text setting, so the plain body font never counts as bold.
    static func traits(of font: Font?) -> (bold: Bool, italic: Bool) {
        font.map { RichTextBridge.traits(of: $0, in: context) } ?? (false, false)
    }

    private static let context = EnvironmentValues().fontResolutionContext

    /// Before 26, `RichTextView` shows nothing else anyway.
    static func constrain(_ text: inout AttributedString) {
        if #available(iOS 26.0, macOS 26.0, *) { Definition().constrain(&text) }
    }

    /// Colors, sizes and the like have no attribute in the scope.
    @available(iOS 26.0, macOS 26.0, *)
    struct Definition: AttributedTextFormattingDefinition {
        struct Scope: AttributeScope {
            let font: AttributeScopes.SwiftUIAttributes.FontAttribute
            let underlineStyle: AttributeScopes.SwiftUIAttributes.UnderlineStyleAttribute
            let strikethroughStyle: AttributeScopes.SwiftUIAttributes.StrikethroughStyleAttribute
            let link: AttributeScopes.FoundationAttributes.LinkAttribute
        }

        var body: some AttributedTextFormattingDefinition<Scope> {
            BodyFontTraits()
            // Any other line style (double, dotted, colored) becomes a plain single line.
            ValueConstraint(for: \.underlineStyle, values: [nil, .single], default: .single)
            ValueConstraint(for: \.strikethroughStyle, values: [nil, .single], default: .single)
        }
    }

    @available(iOS 26.0, macOS 26.0, *)
    private struct BodyFontTraits: AttributedTextValueConstraint {
        typealias Scope = Definition.Scope
        typealias AttributeKey = AttributeScopes.SwiftUIAttributes.FontAttribute

        func constrain(_ container: inout Attributes) {
            guard let font = container.font else { return }
            let traits = BeamOverTextFormatting.traits(of: font)
            container.font = RichTextBridge.font(bold: traits.bold, italic: traits.italic)
        }
    }
}

private typealias FontKey = AttributeScopes.SwiftUIAttributes.FontAttribute
private typealias UnderlineKey = AttributeScopes.SwiftUIAttributes.UnderlineStyleAttribute
private typealias StrikeKey = AttributeScopes.SwiftUIAttributes.StrikethroughStyleAttribute

enum TextStyle {
    case bold, italic, underline, strikethrough
}

extension TextCursor {
    /// As the format buttons do: what counts is the style at the beginning of the selection.
    mutating func toggle(_ style: TextStyle, in text: inout AttributedString) {
        let typing = typingAttributes(in: text)
        let traits = BeamOverTextFormatting.traits(of: typing[FontKey.self])
        transformAttributes(in: &text) {
            switch style {
            case .bold: $0[FontKey.self] = RichTextBridge.font(bold: !traits.bold, italic: BeamOverTextFormatting.traits(of: $0[FontKey.self]).italic)
            case .italic: $0[FontKey.self] = RichTextBridge.font(bold: BeamOverTextFormatting.traits(of: $0[FontKey.self]).bold, italic: !traits.italic)
            case .underline: $0[UnderlineKey.self] = typing[UnderlineKey.self] == nil ? .single : nil
            case .strikethrough: $0[StrikeKey.self] = typing[StrikeKey.self] == nil ? .single : nil
            }
        }
    }
}

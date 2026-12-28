import SwiftUI

/// Constrains whatever the editor takes in (typing, shortcuts, pasting, drag and drop) to what BeamOver sends;
/// colors, sizes and the like have no attribute in the scope.
struct BeamOverTextFormatting: AttributedTextFormattingDefinition {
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

    /// Nil is the editor's plain body font.
    static func font(bold: Bool, italic: Bool) -> Font? {
        guard bold || italic else { return nil }
        var font = Font.body
        if bold { font = font.bold() }
        if italic { font = font.italic() }
        return font
    }

    /// Resolved without the user's Bold Text setting, so the plain body font never counts as bold.
    static func traits(of font: Font?) -> (bold: Bool, italic: Bool) {
        guard let resolved = font?.resolve(in: context) else { return (false, false) }
        return (resolved.isBold, resolved.isItalic)
    }

    private static let context = EnvironmentValues().fontResolutionContext
}

private struct BodyFontTraits: AttributedTextValueConstraint {
    typealias Scope = BeamOverTextFormatting.Scope
    typealias AttributeKey = AttributeScopes.SwiftUIAttributes.FontAttribute

    func constrain(_ container: inout Attributes) {
        guard let font = container.font else { return }
        let traits = BeamOverTextFormatting.traits(of: font)
        container.font = BeamOverTextFormatting.font(bold: traits.bold, italic: traits.italic)
    }
}

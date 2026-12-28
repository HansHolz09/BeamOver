import Foundation

/// `THIRD_PARTY_NOTICES.md` from the root of the repository, which is bundled as it is: the works whose
/// "In" line names this platform, each with the text of its license. The file's first paragraphs say how a
/// section is written.
enum LicenseNotices {
    struct Work: Identifiable, Hashable {
        var id: String { title }
        let title: String
        let license: String
        let notice: [AttributedString]
        let licenseText: [AttributedString]
    }

    private struct Section {
        let title: String
        let license: String?
        let paragraphs: [String]
    }

    #if os(iOS)
    private static let platform = "iOS"
    #else
    private static let platform = "macOS"
    #endif

    static let works: [Work] = {
        guard let url = Bundle.main.url(forResource: "THIRD_PARTY_NOTICES", withExtension: "md"),
              let text = try? String(contentsOf: url, encoding: .utf8) else { return [] }
        let sections = Self.sections(of: text)
        return sections.compactMap { section in
            guard let license = section.license else { return nil }
            let text = sections.first { $0.license == nil && $0.title == license }?.paragraphs ?? []
            return Work(title: section.title, license: license, notice: section.paragraphs.map(linked), licenseText: text.map(linked))
        }
    }()

    private static func sections(of text: String) -> [Section] {
        let apps = "**In:** ", license = "**License:** "
        return ("\n" + text).components(separatedBy: "\n## ").dropFirst().compactMap { section in
            // A heading of the first level ends the section before it.
            let lines = section.components(separatedBy: "\n# ")[0].split(separator: "\n").map(String.init)
            func value(_ marker: String) -> String? { lines.first { $0.hasPrefix(marker) }.map { String($0.dropFirst(marker.count)) } }
            guard let title = lines.first,
                  value(apps)?.components(separatedBy: ", ").contains(platform) == true else { return nil }
            return Section(title: title, license: value(license),
                           paragraphs: lines.dropFirst().filter { !$0.hasPrefix(apps) && !$0.hasPrefix(license) })
        }
    }

    private static let links = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)

    /// The texts are in English in every language of the app.
    private static func linked(_ paragraph: String) -> AttributedString {
        var text = AttributedString(paragraph)
        text.languageIdentifier = "en"
        for match in links?.matches(in: paragraph, range: NSRange(paragraph.startIndex..., in: paragraph)) ?? [] {
            guard let url = match.url, let range = Range(match.range, in: text) else { continue }
            text[range].link = url
        }
        return text
    }
}

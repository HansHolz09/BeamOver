import Foundation

func symbol(for mime: String?) -> String {
    guard let mime else { return "doc" }
    if mime.hasPrefix("image/") { return "photo" }
    if mime.hasPrefix("video/") { return "film" }
    if mime.hasPrefix("audio/") { return "waveform" }
    if mime == "application/pdf" { return "doc.richtext" }
    if mime.contains("zip") { return "doc.zipper" }
    return "doc"
}

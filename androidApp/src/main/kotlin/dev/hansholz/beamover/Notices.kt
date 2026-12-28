package dev.hansholz.beamover

import android.content.Context

/** A work in BeamOver, or, without a [license] of its own, the text of a license. */
internal class Notice(val title: String, val license: String?, val text: String)

/** What THIRD_PARTY_NOTICES.md says about the Android app. The build copies it into the assets; the file describes its format. */
internal class Notices(val works: List<Notice>, val licenses: List<Notice>) {
    companion object {
        const val ASSET = "THIRD_PARTY_NOTICES.md"
        private const val IN = "**In:** "
        private const val LICENSE = "**License:** "

        fun load(context: Context) = parse(context.assets.open(ASSET).bufferedReader().use { it.readText() })

        fun parse(file: String): Notices {
            val sections = file.split(Regex("^(?=#{1,2} )", RegexOption.MULTILINE)).filter { it.startsWith("## ") }
            val all = sections.mapNotNull { section ->
                val paragraphs = section.trim().split("\n\n")
                fun field(name: String) = paragraphs.firstOrNull { it.startsWith(name) }?.removePrefix(name)
                if ("Android" !in field(IN).orEmpty().split(", ")) return@mapNotNull null
                val text = paragraphs.drop(1).filterNot { it.startsWith(IN) || it.startsWith(LICENSE) }
                Notice(paragraphs.first().removePrefix("## "), field(LICENSE), text.joinToString("\n\n"))
            }
            val (works, licenses) = all.partition { it.license != null }
            return Notices(works, licenses)
        }
    }
}

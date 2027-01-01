package dev.hansholz.beamover.core

import kotlin.test.*

class InitialsTest {
    private fun check(vararg expected: Pair<String, String>) {
        val wrong = expected.mapNotNull { (name, initials) -> Initials.of(name).let { if (it == initials) null else "\"$name\": \"$it\" instead of \"$initials\"" } }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test fun people() = check(
        "Anna" to "AN", "anna" to "AN", "A" to "A", "Anna Müller" to "AM", "anna müller" to "AM", "Anna Maria Müller" to "AM",
        "Anna-Lena" to "AL", "anna.mueller" to "AM", "anna_mueller" to "AM", "J. R. Smith" to "JR", "Dr. Müller" to "DM", "Öznur" to "ÖZ",
        "Émile Zola" to "ÉZ", "ßeta" to "SE", "JohnDoe" to "JD", "McDonald" to "MD", "HansPeter07" to "HP", "Li" to "LI", "DJ Bobo" to "DB",
    )

    @Test fun apostrophesBelongToTheWord() = check(
        "Ben’s iPhone" to "BI", "Ben's iPhone" to "BI", "Ben`s iPhone" to "BI", "Ben´s iPhone" to "BI", "Jess’ iPad" to "JI", "Ben’s" to "BE",
        "O’Connor" to "OC", "O'Connor's MacBook" to "OM", "D’Angelo" to "DA", "Ayşe'nin iPhone'u" to "AI", "Мар'яна" to "МА",
        "'Kitchen'" to "KI", "‘Kitchen’ iPad" to "KI", "Rock 'n' Roll" to "RR",
    )

    @Test fun bracketsCountLast() = check(
        "Anna (Work)" to "AW", "Anna Müller (Work)" to "AM", "iPhone (Jan)" to "IJ", "iPhone (2)" to "I2", "iPhone (12)" to "IP",
        "[Work] Laptop" to "WL", "[Work] Anna Müller" to "AM", "(Anna)" to "AN", "Anna (" to "AN", "Anna (Work" to "AW", "Anna :)" to "AN", "Anna ()" to "AN",
        "Pixel 9 Pro (Anna)" to "P9", "{Anna} <Müller>" to "AM", "Anna（仕事）" to "A仕",
    )

    @Test fun smallWordsArePassedOver() = check(
        "iPhone von Franz" to "IF", "iPhone de Marie" to "IM", "iPhone d’Émilie" to "IÉ", "iPad d'anna" to "IA", "Mac de l’équipe" to "MÉ", "Mac dell'ufficio" to "MU",
        "iPhone di Marco" to "IM", "iPhone de João" to "IJ", "iPhone van Jan" to "IJ", "Handy der Familie Meyer" to "HF", "Anna und Ben" to "AB",
        "Anna & Ben" to "AB", "Anna+Ben" to "AB", "Anna y" to "AY", "De Niro" to "DN", "von Berg" to "VB", "The Beast" to "TB", "la casa" to "LC",
    )

    @Test fun devices() = check(
        "iPhone" to "IP", "iPad" to "IP", "iPad Pro" to "IP", "MacBook" to "MB", "MacBook Air" to "MA", "OnePlus" to "OP", "Pixel 9 Pro" to "P9",
        "Pixel 10 Pro" to "PP", "Pixel Tablet" to "PT", "iPhone 15" to "IP", "iPhone 15 Pro" to "IP", "Galaxy S24 Ultra" to "GS", "Xperia 5" to "X5", "S23" to "S", "SM-G991B" to "SG",
        "DESKTOP-4F7K2L1" to "D4", "R2D2" to "R2", "C-3PO" to "C3", "PC-1" to "P1", "TV" to "TV", "MacBook-Pro.local" to "MP", "Redmi Note 12" to "RN",
    )

    @Test fun numbers() = check("7" to "7", "42" to "42", "007" to "00", "2024 Laptop" to "LA", "3 iPhone" to "3I", "#1" to "1")

    @Test fun emojiAndSymbolsOnlyWithoutLetters() = check(
        "🔥 Anna" to "AN", "Anna 🔥" to "AN", "Anna🔥Ben" to "AB", "🔥" to "🔥", "🔥🎉" to "🔥", "👨‍👩‍👧" to "👨‍👩‍👧", "👍🏽" to "👍🏽", "🇩🇪🇫🇷" to "🇩🇪",
        "❤️" to "❤️", "❤️‍🔥" to "❤️‍🔥", "1️⃣" to "1️⃣", "🏴󠁧󠁢󠁥󠁮󠁧󠁿" to "🏴󠁧󠁢󠁥󠁮󠁧󠁿", "★ Anna ★" to "AN", "Anna <3" to "AN", "★" to "★", "👩‍💻 Ben’s Mac" to "BM",
    )

    @Test fun nothingToShow() = check("" to "?", "   " to "?", "..." to "?", "?!" to "?", "()" to "?", "'" to "?", "\u202E\u200B" to "?", "-_-" to "?", "\uD83D" to "?")

    @Test fun otherScripts() = check(
        "Иван Петров" to "ИП", "Іван" to "ІВ", "Γιώργος Παππάς" to "ΓΠ", "דנה כהן" to "דכ", "Hiếu Nguyễn" to "HN", "გიორგი" to "გი",
        "张伟" to "张伟", "王小明" to "王小", "张伟的iPhone" to "张伟", "张伟的 iPhone" to "张伟", "太郎のiPhone" to "太郎", "山田 太郎" to "山田", "タブレット" to "タブ",
        "지민의 iPhone" to "지민", "李 iPhone" to "李", "iPhone 太郎" to "I太", "𠮷野家" to "𠮷野",
        "محمد" to "م", "محمد علي" to "م\u200Cع", "iPhone محمد" to "Iم",
        "प्रिया" to "प्रिया", "अनिल शर्मा" to "अश", "สมชาย" to "สม", "ที่บ้าน" to "ที่บ้",
    )

    @Test fun charactersStayWhole() = check(
        "A\u0308nne" to "ÄN", "e\u0301mile zola" to "ÉZ", "𝓐𝓷𝓷𝓪" to "𝓐𝓷", "\u202AAnna\u202C" to "AN", "An\u200Bna" to "AN", "Ａｎｎａ" to "ＡＮ",
    )

    @Test fun heapsOfAccentsAreCut() {
        val zalgo = "Z" + "\u0336".repeat(60) + "algo"
        assertTrue(Initials.of(zalgo).length <= 8)
        assertTrue(Initials.of(zalgo).startsWith("Z"))
    }
}

package com.annhonii.revault

/** Copies only the large-tile entries of SystemUI's quick_settings_prefs.xml. */
object TileSizes {
    val names = listOf("large_tiles_specs", "large_tiles_default")

    private fun pattern(name: String) = Regex(
        """[ \t]*<(\w+) name="$name"(?:[^>]*/>|[^>]*>.*?</\1>)\n?""", RegexOption.DOT_MATCHES_ALL)

    fun extract(xml: String, name: String): String? = pattern(name).find(xml)?.value

    /** Replaces (or adds) the saved entries and leaves every other preference alone. */
    fun merge(xml: String, saved: Map<String, String>): String {
        var out = xml.replace("<map />", "<map>\n</map>")
        for ((name, element) in saved) {
            if (name !in names) continue
            out = pattern(name).replace(out, "")
            val end = out.lastIndexOf("</map>")
            require(end >= 0) { "Unexpected SystemUI preferences file" }
            out = out.substring(0, end) + element.trimEnd() + "\n" + out.substring(end)
        }
        return out
    }
}

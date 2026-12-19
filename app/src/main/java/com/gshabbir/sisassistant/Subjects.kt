package com.gshabbir.sisassistant

/** Matches a subject name shown in SIS with a CSV column header (works for any class). */
object Subjects {
    fun canon(raw: String): String {
        val n = raw.lowercase().replace(Regex("[^a-z]"), "")
        return when {
            n.contains("math") -> "math"
            n.contains("pak") -> "pak"
            n.contains("phys") -> "phys"
            n.contains("chem") -> "chem"
            n.contains("bio") -> "bio"
            n.contains("computer") || n.startsWith("comp") || n.startsWith("ict") -> "comp"
            n.startsWith("eng") -> "eng"
            n.startsWith("urdu") || n == "urd" -> "urdu"
            n.startsWith("isl") -> "isl"
            n.contains("tarjum") || n.contains("quran") || n == "toq" -> "toq"
            n.contains("civic") || n == "civ" -> "civ"
            n.contains("educ") || n == "edu" -> "edu"
            n.contains("geog") || n == "geo" -> "geo"
            n.contains("hist") -> "hist"
            n.contains("arab") -> "arab"
            n.contains("social") || n == "sst" -> "soc"
            n.contains("agri") -> "agri"
            n.contains("knowledge") || n == "gk" -> "gk"
            n.contains("science") -> "sci"
            else -> n
        }
    }

    fun find(sisName: String, headers: Collection<String>): String? {
        val c = canon(sisName)
        if (c.isEmpty()) return null
        return headers.firstOrNull { canon(it) == c }
    }
}

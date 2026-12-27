package com.gshabbir.sisassistant

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.util.zip.ZipInputStream

/** Reads a CSV or Excel (.xlsx) student list with its columns in any order. */
object Table {
    class Person(val roll: String, val name: String, val father: String, val formB: String, val section: String)

    fun read(bytes: ByteArray): List<List<String>> =
        if (bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) xlsx(bytes)
        else Store.parseCsv(bytes.toString(Charsets.UTF_8))

    private fun xlsx(bytes: ByteArray): List<List<String>> {
        val parts = HashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name == "xl/sharedStrings.xml" || e.name.startsWith("xl/worksheets/sheet")) parts[e.name] = z.readBytes()
            }
        }
        fun parser(b: ByteArray) = Xml.newPullParser().apply { setInput(b.inputStream(), "UTF-8") }
        val shared = ArrayList<String>()
        parts["xl/sharedStrings.xml"]?.let {
            val p = parser(it); val text = StringBuilder()
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "t") text.append(p.nextText())
                if (p.eventType == XmlPullParser.END_TAG && p.name == "si") { shared.add(text.toString()); text.setLength(0) }
            }
        }
        val name = parts.keys.filter { it.startsWith("xl/worksheets/") }
            .minByOrNull { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 } ?: error("No sheet in Excel file")
        val p = parser(parts.getValue(name))
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>(); var col = 0; var type = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG) when (p.name) {
                "row" -> row = ArrayList()
                "c" -> {
                    type = p.getAttributeValue(null, "t").orEmpty()
                    col = p.getAttributeValue(null, "r").orEmpty().takeWhile { it.isLetter() }
                        .fold(0) { n, c -> n * 26 + (c - 'A' + 1) } - 1
                }
                "v", "t" -> {
                    var v = p.nextText()
                    if (type == "s") v = shared.getOrElse(v.toIntOrNull() ?: -1) { "" }
                    // Long numbers (B-Form) may be stored as 3.3203E12.
                    else if (type == "" || type == "n") v = v.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: v
                    val at = if (col >= 0) col else row.size
                    while (row.size <= at) row.add("")
                    row[at] = row[at] + v
                }
            } else if (p.eventType == XmlPullParser.END_TAG && p.name == "row" && row.any { it.isNotBlank() }) rows.add(row)
        }
        return rows
    }

    /** Needs only a B-Form or an enrollment column; everything else is optional. */
    fun people(rows: List<List<String>>): List<Person> {
        fun norm(s: String) = s.lowercase().replace(Regex("[^a-z]"), "")
        val names = listOf(
            listOf("enrl", "enrollmentnumber", "enrollmentno", "enrollment", "enrolment", "enrolmentno", "rollenrollment", "rollno", "roll"),
            listOf("formb", "bform", "formbno", "bformno", "bformnumber", "formbnumber"),
            listOf("studentname", "nameform", "name", "student", "namesis"),
            listOf("fathername", "fatherform", "father", "fathersis"),
            listOf("section", "class", "classsection"))
        val start = rows.indexOfFirst { r -> r.any { norm(it) in names[0] + names[1] } }
        require(start >= 0) { "File needs a B-Form or Enrollment column header" }
        val head = rows[start].map { norm(it) }
        val at = names.map { list -> list.map { head.indexOf(it) }.firstOrNull { it >= 0 } ?: -1 }
        return rows.drop(start + 1).map { r ->
            fun g(i: Int) = r.getOrElse(at[i]) { "" }.trim()
            Person(g(0), g(2), g(3), g(1).filter { it.isDigit() }, g(4))
        }.filter { it.formB.length == 13 || it.roll.isNotBlank() }
            .distinctBy { it.formB.ifBlank { "e" + it.roll } }
    }
}

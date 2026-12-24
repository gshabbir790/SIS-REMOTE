package com.gshabbir.sisassistant

import android.content.Context
import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Local-only verification state. Never shared with remote management. */
object Verification {
    fun master(c: Context): JSONArray {
        val imported = prefs(c).getString("master", null)
        return if (imported != null) JSONArray(imported) else JSONArray(c.assets.open("monthly_verification_master.json").bufferedReader().use { it.readText() })
    }
    /** Validate the complete CSV before replacing any local data. */
    fun parseMaster(csv: String): JSONArray {
        val text = csv.removePrefix("\uFEFF")
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>(); val field = StringBuilder(); var quoted = false; var closed = false; var i = 0
        fun endField() { row.add(field.toString().trim()); field.setLength(0); closed = false }
        fun endRow() { endField(); if (row.any { it.isNotBlank() }) rows.add(row); row = mutableListOf() }
        while (i < text.length) {
            val ch = text[i]
            if (quoted) {
                if (ch == '"') { if (i+1 < text.length && text[i+1] == '"') { field.append('"'); i++ } else { quoted = false; closed = true } }
                else field.append(ch)
            } else when (ch) {
                '"' -> { require(field.isEmpty() && !closed) { "Invalid CSV quote" }; quoted = true }
                ',' -> endField()
                '\n', '\r' -> { endRow(); if (ch == '\r' && i+1 < text.length && text[i+1] == '\n') i++ }
                else -> { require(!closed || ch.isWhitespace()) { "Invalid CSV after quote" }; field.append(ch) }
            }
            i++
        }
        require(!quoted) { "Unclosed CSV quote" }; if (field.isNotEmpty() || row.isNotEmpty() || closed) endRow()
        require(rows.size >= 2) { "CSV has no student records" }
        val headers = rows.first().map { it.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") }
        val required = listOf("section", "studentname", "fathername", "bform", "enrollmentnumber")
        require(required.all { h -> headers.count { it == h } == 1 }) { "Required headers: Section, Student Name, Father Name, B-Form, Enrollment Number" }
        val indexes = required.map { headers.indexOf(it) }; val seen = mutableSetOf<String>(); val out = JSONArray()
        for ((n, r) in rows.drop(1).withIndex()) {
            require(r.size == headers.size) { "CSV row ${n+2}: wrong column count" }
            val v = indexes.map { r[it] }; val b = key(v[3])
            require(v[0].isNotBlank() && v[1].isNotBlank() && v[2].isNotBlank() && v[4].isNotBlank()) { "CSV row ${n+2}: missing identity field" }
            require(b.length == 13 && v[3].all { it.isDigit() || it == '-' || it.isWhitespace() }) { "CSV row ${n+2}: invalid B-Form" }
            require(seen.add(b)) { "CSV row ${n+2}: duplicate B-Form" }
            out.put(JSONObject().put("section",v[0]).put("name",v[1]).put("father",v[2]).put("b",b).put("enrollment",v[4]))
        }
        return out
    }
    fun importMaster(c: Context, master: JSONArray) {
        check(prefs(c).edit().putString("master", master.toString()).remove("records").commit()) { "Could not save CSV" }
    }
    private fun prefs(c: Context) = c.getSharedPreferences("monthly_verification_v1", Context.MODE_PRIVATE)
    fun records(c: Context): JSONObject = try { JSONObject(prefs(c).getString("records", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    fun key(s: String) = s.filter { it.isDigit() }
    fun subjectKey(s: String) = s.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
    fun save(c: Context, b: String, result: JSONObject) {
        val r = records(c); r.put(key(b), result)
        check(prefs(c).edit().putString("records", r.toString()).commit()) { "Could not save verification progress" }
    }
    fun clear(c: Context) { prefs(c).edit().remove("records").commit() }
    fun export(c: Context, completion: String): Boolean {
        if (!Access.can(c, Access.P_SAVE_REPORT)) return false
        val master = master(c); val records = records(c)
        val subjects = linkedMapOf<String, String>()
        for (i in 0 until master.length()) {
            val s = master.getJSONObject(i); val a = records.optJSONObject(key(s.optString("b")))?.optJSONArray("subjects") ?: continue
            for (j in 0 until a.length()) { val v = a.getJSONObject(j).optString("name"); subjects.putIfAbsent(subjectKey(v), v) }
        }
        val header = mutableListOf("Section", "Student Name", "Father Name", "B-Form", "Enrollment Number")
        subjects.values.forEach { header.add("$it – Obtained Marks"); header.add("$it – Total Marks") }
        header.addAll(listOf("Verification Status", "Error Details", "Profile Found", "Monthly Test Opened", "Result Read", "Subjects Detected"))
        val rows = mutableListOf<List<String>>(header)
        val status = mutableMapOf<String, Int>(); val stats = linkedMapOf<String, IntArray>()
        subjects.keys.forEach { stats[it] = IntArray(5) } // found, marks, missing, obtained, total
        var found = 0
        for (i in 0 until master.length()) {
            val s = master.getJSONObject(i); val r = records.optJSONObject(key(s.optString("b")))
            val st = r?.optString("status") ?: "NOT PROCESSED"; status[st] = (status[st] ?: 0) + 1
            if (r?.optBoolean("found") == true) found++
            val a = r?.optJSONArray("subjects") ?: JSONArray(); val map = mutableMapOf<String, JSONObject>()
            for (j in 0 until a.length()) { val v = a.getJSONObject(j); map[subjectKey(v.optString("name"))] = v }
            val line = mutableListOf(s.optString("section"), s.optString("name"), s.optString("father"), s.optString("b"), s.optString("enrollment"))
            for (k in subjects.keys) {
                val v = map[k]; val obtained = v?.optString("obtained", "") ?: ""; val total = v?.optString("total", "") ?: ""
                line.add(obtained); line.add(total)
                if (v != null) {
                    val n = stats.getValue(k); n[0]++
                    if (obtained.isBlank()) n[2]++ else n[1]++
                    val o = obtained.toIntOrNull(); val t = total.toIntOrNull()
                    if (o != null && t != null) { n[3] += o; n[4] += t }
                }
            }
            line.addAll(listOf(st, r?.optString("error") ?: "", (r?.optBoolean("found") == true).toString(), (r?.optBoolean("opened") == true).toString(), (r?.optBoolean("read") == true).toString(), map.size.toString())); rows.add(line)
        }
        val summary = mutableListOf<List<String>>(listOf("Metric", "Value"), listOf("Total students in master list", master.length().toString()), listOf("Students found in SIS", found.toString()), listOf("Students verified", (status["VERIFIED"] ?: 0).toString()), listOf("Students with missing results", (status["NO RESULT FOUND"] ?: 0).toString()), listOf("Partial data", (status["PARTIAL DATA"] ?: 0).toString()), listOf("Students not found", (status["STUDENT NOT FOUND"] ?: 0).toString()), listOf("Students with errors", ((status["READ ERROR"] ?: 0)+(status["PROFILE MISMATCH"] ?: 0)+(status["MONTHLY TEST NOT AVAILABLE"] ?: 0)).toString()), listOf("Unique subjects", subjects.size.toString()), listOf("Final run completion status", completion))
        val sub = mutableListOf<List<String>>(listOf("Subject Name", "Students with marks available", "Students with missing marks", "Total obtained marks", "Total maximum marks", "Average marks"))
        val catalog = mutableListOf<List<String>>(listOf("Subject Name", "Students found"))
        for ((k, name) in subjects) {
            val n = stats.getValue(k); sub.add(listOf(name, n[1].toString(), n[2].toString(), if(n[4]>0) n[3].toString() else "", if(n[4]>0) n[4].toString() else "", if(n[1]>0 && n[4]>0) String.format(Locale.US, "%.2f", n[3].toDouble()/n[1]) else "")); catalog.add(listOf(name,n[0].toString()))
        }
        return try {
            val v = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, "SIS_Monthly_Verification_${Exporter.stamp()}.xlsx"); put(MediaStore.Downloads.MIME_TYPE,"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"); put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS+"/SISHelper") }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,v) ?: return false
            try { c.contentResolver.openOutputStream(uri)?.use { Xlsx.write(it, listOf("SIS Monthly Test Verification" to rows, "Subject Summary" to sub, "Verification Summary" to summary, "Subject Catalog" to catalog)) } ?: error("Cannot open report") } catch(e: Exception) { c.contentResolver.delete(uri,null,null); throw e }
            true
        } catch (_: Exception) { false }
    }
}

/** Minimal OOXML writer: inline strings preserve identifiers and never evaluate formulas. */
internal object Xlsx {
    private fun esc(s: String) = s.filter { it == '\t' || it == '\n' || it == '\r' || it.code >= 32 }.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")
    private fun col(n: Int): String { var x=n+1; var s=""; while(x>0){ x--; s=('A'+(x%26))+s; x/=26 }; return s }
    fun write(out: java.io.OutputStream, sheets: List<Pair<String,List<List<String>>>>) {
        ZipOutputStream(out).use { z ->
            fun entry(name: String, xml: String) { z.putNextEntry(ZipEntry(name)); z.write(xml.toByteArray(Charsets.UTF_8)); z.closeEntry() }
            val ns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            val rel="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            entry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>"""+sheets.indices.joinToString(""){"<Override PartName=\"/xl/worksheets/sheet${it+1}.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"}+"</Types>")
            val pkg="http://schemas.openxmlformats.org/package/2006/relationships"
            entry("_rels/.rels", "<Relationships xmlns=\"$pkg\"><Relationship Id=\"rId1\" Type=\"$rel/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>")
            entry("xl/workbook.xml", "<workbook xmlns=\"$ns\" xmlns:r=\"$rel\"><sheets>"+sheets.mapIndexed { i,p -> "<sheet name=\"${esc(p.first)}\" sheetId=\"${i+1}\" r:id=\"rId${i+1}\"/>" }.joinToString("")+"</sheets></workbook>")
            entry("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"$pkg\">"+sheets.indices.joinToString(""){"<Relationship Id=\"rId${it+1}\" Type=\"$rel/worksheet\" Target=\"worksheets/sheet${it+1}.xml\"/>"}+"<Relationship Id=\"styles\" Type=\"$rel/styles\" Target=\"styles.xml\"/></Relationships>")
            entry("xl/styles.xml", """<styleSheet xmlns="$ns"><fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><color rgb="FFFFFFFF"/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="5"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FF24466B"/></patternFill></fill><fill><patternFill patternType="solid"><fgColor rgb="FFEAF2F8"/></patternFill></fill><fill><patternFill patternType="solid"><fgColor rgb="FFFFE4CC"/></patternFill></fill></fills><borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="4"><xf numFmtId="49" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/><xf numFmtId="49" fontId="1" fillId="2" borderId="0" xfId="0" applyFill="1" applyFont="1"/><xf numFmtId="49" fontId="0" fillId="3" borderId="0" xfId="0" applyFill="1"/><xf numFmtId="49" fontId="0" fillId="4" borderId="0" xfId="0" applyFill="1"/></cellXfs><cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>""")
            sheets.forEachIndexed { idx, pair ->
                val rows=pair.second; val width=rows.maxOfOrNull { it.size } ?: 1
                val xml=StringBuilder("<worksheet xmlns=\"$ns\"><sheetViews><sheetView workbookViewId=\"0\"><pane xSplit=\"${if(idx==0) 5 else 0}\" ySplit=\"1\" topLeftCell=\"${if(idx==0) "F2" else "A2"}\" activePane=\"bottomRight\" state=\"frozen\"/></sheetView></sheetViews><cols>")
                for (i in 0 until width) { val len=rows.maxOfOrNull { it.getOrElse(i){""}.length } ?: 12; xml.append("<col min=\"${i+1}\" max=\"${i+1}\" width=\"${(len+2).coerceIn(14,55)}\" customWidth=\"1\"/>") }
                xml.append("</cols><sheetData>")
                rows.forEachIndexed { ri,row -> xml.append("<row r=\"${ri+1}\">"); row.forEachIndexed { ci,v ->
                    val style=if(ri==0) 1 else if(v=="VERIFIED") 2 else if(v.contains("ERROR") || v.contains("MISMATCH") || v.contains("NOT FOUND") || v=="PARTIAL DATA" || (idx==0 && v.isBlank() && ci>=5 && ci<row.size-6 && row[row.size-6]=="PARTIAL DATA")) 3 else if(ri%2==0) 2 else 0
                    xml.append("<c r=\"${col(ci)}${ri+1}\" s=\"$style\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(v)}</t></is></c>")
                }; xml.append("</row>") }
                xml.append("</sheetData><autoFilter ref=\"A1:${col(width-1)}${rows.size}\"/></worksheet>"); entry("xl/worksheets/sheet${idx+1}.xml",xml.toString())
            }
        }
    }
}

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
    /** Accepts CSV or Excel. "b" identifies the record: the B-Form, else the enrollment number. */
    fun parseMaster(bytes: ByteArray): JSONArray {
        val out = JSONArray()
        for (p in Table.people(Table.read(bytes))) {
            val form = if (p.formB.length == 13) p.formB else ""
            out.put(JSONObject().put("section", p.section).put("name", p.name).put("father", p.father)
                .put("form", form).put("b", form.ifBlank { p.roll }).put("enrollment", p.roll))
        }
        require(out.length() > 0) { "No students with a B-Form or Enrollment number" }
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
    fun export(c: Context, completion: String, out: java.io.OutputStream? = null): Boolean {
        if (!Access.can(c, Access.P_SAVE_REPORT)) return false
        val master = master(c); val records = records(c)
        val subjects = linkedMapOf<String, String>()
        for (i in 0 until master.length()) {
            val s = master.getJSONObject(i); val a = records.optJSONObject(key(s.optString("b")))?.optJSONArray("subjects") ?: continue
            for (j in 0 until a.length()) { val v = a.getJSONObject(j).optString("name"); subjects.putIfAbsent(subjectKey(v), v) }
        }
        val header = mutableListOf("Section", "Student Name", "Father Name", "B-Form", "Enrollment Number")
        fun marks(t: String) = t.replace("/", "").trim()
        for ((k, label) in subjects) {
            val totals = linkedSetOf<String>()
            for (b in records.keys()) records.optJSONObject(b)?.optJSONArray("subjects")?.let { a ->
                for (j in 0 until a.length()) a.getJSONObject(j).let {
                    if (subjectKey(it.optString("name")) == k) marks(it.optString("total")).let { t -> if (t.isNotBlank()) totals.add(t) }
                }
            }
            header.add(if (totals.isEmpty()) label else "$label (/${totals.joinToString()})")
        }
        header.addAll(listOf("Total Obtained", "Total Marks", "Percentage", "Verification Status", "Error Details", "Profile Found", "Monthly Test Opened", "Result Read", "Subjects Detected"))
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
            fun pick(k: String, found: String) = s.optString(k).ifBlank { r?.optString(found).orEmpty() }
            val line = mutableListOf(pick("section", "class"), pick("name", "name"), pick("father", "father"),
                s.optString("form", s.optString("b")), s.optString("enrollment"))
            var sum = 0.0; var max = 0.0; var any = false
            for (k in subjects.keys) {
                val v = map[k]; val obtained = v?.optString("obtained", "") ?: ""; val total = marks(v?.optString("total", "") ?: "")
                line.add(obtained)
                if (v != null) {
                    max += total.toDoubleOrNull() ?: 0.0
                    obtained.toDoubleOrNull()?.let { sum += it }
                    if (obtained.isNotBlank()) any = true
                }
                if (v != null) {
                    val n = stats.getValue(k); n[0]++
                    if (obtained.isBlank()) n[2]++ else n[1]++
                    val o = obtained.toIntOrNull(); val t = total.toIntOrNull()
                    if (o != null && t != null) { n[3] += o; n[4] += t }
                }
            }
            fun num(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
            line.addAll(listOf(if (any) num(sum) else "", if (max > 0) num(max) else "",
                if (any && max > 0) String.format(Locale.US, "%.1f%%", sum * 100 / max) else "", st, r?.optString("error") ?: "", (r?.optBoolean("found") == true).toString(), (r?.optBoolean("opened") == true).toString(), (r?.optBoolean("read") == true).toString(), map.size.toString())); rows.add(line)
        }
        val summary = mutableListOf<List<String>>(listOf("Metric", "Value"), listOf("Total students in master list", master.length().toString()), listOf("Students found in SIS", found.toString()), listOf("Students verified", (status["VERIFIED"] ?: 0).toString()), listOf("Students with missing results", (status["NO RESULT FOUND"] ?: 0).toString()), listOf("Partial data", (status["PARTIAL DATA"] ?: 0).toString()), listOf("Students not found", (status["STUDENT NOT FOUND"] ?: 0).toString()), listOf("Students with errors", ((status["READ ERROR"] ?: 0)+(status["PROFILE MISMATCH"] ?: 0)+(status["MONTHLY TEST NOT AVAILABLE"] ?: 0)).toString()), listOf("Unique subjects", subjects.size.toString()), listOf("Final run completion status", completion))
        val sub = mutableListOf<List<String>>(listOf("Subject Name", "Students with marks available", "Students with missing marks", "Total obtained marks", "Total maximum marks", "Average marks"))
        val catalog = mutableListOf<List<String>>(listOf("Subject Name", "Students found"))
        for ((k, name) in subjects) {
            val n = stats.getValue(k); sub.add(listOf(name, n[1].toString(), n[2].toString(), if(n[4]>0) n[3].toString() else "", if(n[4]>0) n[4].toString() else "", if(n[1]>0 && n[4]>0) String.format(Locale.US, "%.2f", n[3].toDouble()/n[1]) else "")); catalog.add(listOf(name,n[0].toString()))
        }
        return try {
            if (out != null) { Xlsx.write(out, listOf("SIS Monthly Test Verification" to rows, "Subject Summary" to sub, "Verification Summary" to summary, "Subject Catalog" to catalog)); return true }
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
                    val style=if(ri==0) 1 else if(v=="VERIFIED") 2 else if(v.contains("ERROR") || v.contains("MISMATCH") || v.contains("NOT FOUND") || v=="PARTIAL DATA" || (idx==0 && v.isBlank() && ci>=5 && ci<row.size-9 && row[row.size-6]=="PARTIAL DATA")) 3 else if(ri%2==0) 2 else 0
                    xml.append("<c r=\"${col(ci)}${ri+1}\" s=\"$style\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(v)}</t></is></c>")
                }; xml.append("</row>") }
                xml.append("</sheetData><autoFilter ref=\"A1:${col(width-1)}${rows.size}\"/></worksheet>"); entry("xl/worksheets/sheet${idx+1}.xml",xml.toString())
            }
        }
    }
}

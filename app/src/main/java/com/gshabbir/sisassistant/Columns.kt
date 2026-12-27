package com.gshabbir.sisassistant

/** Finds columns by their header and returns: roll,name,father,formb,section,namesis,fathersis,group,subjects... */
object Columns {
    private val bform = setOf("bform", "formb", "bformno", "formbno", "bformnumber", "formbnumber", "bayform", "studentbform", "studentformb", "bformcnic", "cnicbform", "studentcnic", "bfom")
    private val roll = setOf("enrl", "enrlno", "enrollment", "enrollmentno", "enrollmentnumber", "enrolment", "enrolmentno", "rollenrollment", "rollno", "roll", "rollnumber")
    private val name = setOf("name", "studentname", "student", "nameofstudent", "studentsname", "nameform", "studentfullname")
    private val father = setOf("father", "fathername", "fathersname", "nameoffather", "fatherform", "fatherguardian", "fatherguardianname")
    private val section = setOf("section", "class", "classsection", "sectionname")
    private val nameSis = setOf("namesis", "sisname")
    private val fatherSis = setOf("fathersis", "sisfather")
    private val group = setOf("group", "studygroup")
    private val skipExact = setOf("sr", "srno", "sno", "serial", "serialno", "no", "age", "sex", "dob", "max", "emis")
    private val skipPart = listOf("total", "percent", "grade", "result", "status", "position", "remark", "rank", "obtain", "gender", "birth", "admission", "school", "mobile", "phone", "contact", "address")

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z]"), "")

    fun normalize(rows: List<List<String>>): List<List<String>> {
        val start = rows.indexOfFirst { r -> r.any { norm(it) in bform } }
        if (start < 0) {
            require(rows.isNotEmpty() && rows[0].size >= 8) { "No B-Form column header found in the file" }
            return rows // old fixed-column layout
        }
        val head = rows[start].map { norm(it) }
        fun at(set: Set<String>) = head.indexOfFirst { it in set }
        val iRoll = at(roll); val iName = at(name); val iFather = at(father); val iForm = at(bform)
        val iSection = at(section); val iNameSis = at(nameSis); val iFatherSis = at(fatherSis); val iGroup = at(group)
        val known = bform + roll + name + father + section + nameSis + fatherSis + group + skipExact
        val subjects = head.indices.filter { i ->
            head[i].isNotEmpty() && head[i] !in known && skipPart.none { head[i].contains(it) }
        }
        val out = ArrayList<List<String>>()
        out.add(listOf("roll", "name_form", "father_form", "form_b", "section", "name_sis", "father_sis", "group") + subjects.map { rows[start][it].trim() })
        for (r in rows.drop(start + 1)) {
            fun g(i: Int) = r.getOrElse(i) { "" }.trim()
            if (r.all { it.isBlank() }) continue
            require(!Regex("""\d[eE]\+\d""").containsMatchIn(g(iForm))) { "B-Form was damaged by Excel (shows as 3.3E+12). Format that column as Text." }
            val n = g(iName).ifEmpty { g(iNameSis) }
            val f = g(iFather).ifEmpty { g(iFatherSis) }
            out.add(listOf(g(iRoll), n, f, g(iForm).filter { it.isDigit() }, g(iSection),
                g(iNameSis).ifEmpty { n }, g(iFatherSis).ifEmpty { f }, g(iGroup)) + subjects.map { g(it) })
        }
        return out
    }

    fun toCsv(rows: List<List<String>>): String =
        rows.joinToString("\n") { r -> r.joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" } }
}

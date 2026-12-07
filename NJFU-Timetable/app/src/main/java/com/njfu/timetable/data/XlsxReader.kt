package com.njfu.timetable.data

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 读取学院发的晚自习安排表（.xlsx）。
 *
 * 格式：每个 sheet 名叫「星期X」，前两列是「教室 | 班级」，
 * 班级列里像 `26101081(30) 26101082(29)` 这样列出多个班。
 * 这里按班号找出这个班在每一天对应的教室。
 */
object XlsxReader {

    fun readClassRooms(input: InputStream, classNo: String): Map<Int, String> {
        val files = HashMap<String, ByteArray>()
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name
                if (name == "xl/workbook.xml" ||
                    name == "xl/sharedStrings.xml" ||
                    name == "xl/_rels/workbook.xml.rels" ||
                    (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))
                ) {
                    files[name] = zip.readBytes()
                }
            }
        }

        val shared = files["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val rels = files["xl/_rels/workbook.xml.rels"]?.let { parseRels(it) } ?: emptyMap()
        val sheets = files["xl/workbook.xml"]?.let { parseWorkbook(it) } ?: return emptyMap()
        val pattern = Regex("(?<![0-9])${Regex.escape(classNo)}(?![0-9])")

        val result = LinkedHashMap<Int, String>()
        for ((sheetName, relId) in sheets) {
            val day = dayOfWeek(sheetName) ?: continue
            val target = rels[relId] ?: continue
            val path = if (target.startsWith("xl/")) target else "xl/" + target.trimStart('/')
            val bytes = files[path] ?: continue
            val rows = parseRows(bytes, shared)
            for (row in rows) {
                val room = row.getOrElse(0) { "" }.trim()
                val classes = row.getOrElse(1) { "" }
                if (room.isEmpty() || classes.isEmpty()) continue
                if (pattern.containsMatchIn(classes)) {
                    result[day] = room
                    break
                }
            }
        }
        return result
    }

    private fun dayOfWeek(name: String): Int? = when {
        name.contains("一") -> 1
        name.contains("二") -> 2
        name.contains("三") -> 3
        name.contains("四") -> 4
        name.contains("五") -> 5
        name.contains("六") -> 6
        name.contains("日") || name.contains("天") -> 7
        else -> null
    }

    private fun parseWorkbook(bytes: ByteArray): List<Pair<String, String>> {
        val parser = Xml.newPullParser()
        parser.setInput(bytes.inputStream(), "UTF-8")
        val out = mutableListOf<Pair<String, String>>()
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "sheet") {
                val name = parser.getAttributeValue(null, "name") ?: ""
                var relId = ""
                for (i in 0 until parser.attributeCount) {
                    if (parser.getAttributeName(i) == "id") {
                        relId = parser.getAttributeValue(i)
                        break
                    }
                }
                if (relId.isNotEmpty()) out.add(name to relId)
            }
            parser.next()
        }
        return out
    }

    private fun parseRels(bytes: ByteArray): Map<String, String> {
        val parser = Xml.newPullParser()
        parser.setInput(bytes.inputStream(), "UTF-8")
        val out = mutableMapOf<String, String>()
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                if (id != null && target != null) out[id] = target
            }
            parser.next()
        }
        return out
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val parser = Xml.newPullParser()
        parser.setInput(bytes.inputStream(), "UTF-8")
        val out = mutableListOf<String>()
        val buffer = StringBuilder()
        var inItem = false
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> {
                        inItem = true
                        buffer.setLength(0)
                    }
                    "t" -> if (inItem) buffer.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> if (parser.name == "si") {
                    out.add(buffer.toString())
                    inItem = false
                }
            }
            parser.next()
        }
        return out
    }

    /** 把 sheet 里每一行读成按列顺序排列的字符串列表。 */
    private fun parseRows(bytes: ByteArray, shared: List<String>): List<List<String>> {
        val parser = Xml.newPullParser()
        parser.setInput(bytes.inputStream(), "UTF-8")
        val rows = mutableListOf<List<String>>()
        var current: MutableMap<Int, String>? = null
        var cellCol = -1
        var cellType = ""
        var value: String? = null
        var inline = false
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> current = HashMap()
                    "c" -> {
                        cellCol = columnIndex(parser.getAttributeValue(null, "r").orEmpty())
                        cellType = parser.getAttributeValue(null, "t").orEmpty()
                        value = null
                    }
                    "v" -> value = parser.nextText()
                    "is" -> inline = true
                    "t" -> if (inline) value = (value ?: "") + parser.nextText()
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "c" -> {
                        val text = when (cellType) {
                            "s" -> value?.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                            else -> value ?: ""
                        }
                        val row = current
                        if (row != null && cellCol >= 0) row[cellCol] = text
                        cellCol = -1
                        value = null
                        inline = false
                    }
                    "is" -> inline = false
                    "row" -> {
                        val row = current
                        if (row != null && row.isNotEmpty()) {
                            val last = row.keys.maxOrNull() ?: -1
                            rows.add((0..last).map { row[it] ?: "" })
                        }
                        current = null
                    }
                }
            }
            parser.next()
        }
        return rows
    }

    /** "B3" -> 1（A 列是 0）。 */
    private fun columnIndex(ref: String): Int {
        var col = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') col = col * 26 + (ch - 'A' + 1) else break
        }
        return col - 1
    }
}

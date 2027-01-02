package com.example.activity

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ExcelSheet(
    val name: String,
    val headers: List<String>,
    val rows: List<List<String>>
)

/**
 * Lightweight, zero-dependency OpenXML (.xlsx) multi-sheet workbook writer.
 * Generates standards-compliant .xlsx files that open natively in Microsoft Excel,
 * Google Sheets, LibreOffice, and Apple Numbers with styled header rows, frozen
 * panes, auto-filters, and column widths.
 */
object XlsxWorkbookWriter {

    fun buildWorkbookBytes(sheets: List<ExcelSheet>): ByteArray {
        val safeSheets = sheets.ifEmpty {
            listOf(ExcelSheet(name = "Logs", headers = listOf("Info"), rows = emptyList()))
        }.mapIndexed { idx, sheet ->
            sheet.copy(name = sanitizeSheetName(sheet.name, idx + 1))
        }

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.setLevel(Deflater.BEST_COMPRESSION)
            writeEntry(zip, "[Content_Types].xml", buildContentTypesXml(safeSheets.size))
            writeEntry(zip, "_rels/.rels", buildRootRelsXml())
            writeEntry(zip, "xl/workbook.xml", buildWorkbookXml(safeSheets))
            writeEntry(zip, "xl/_rels/workbook.xml.rels", buildWorkbookRelsXml(safeSheets.size))
            writeEntry(zip, "xl/styles.xml", buildStylesXml())
            safeSheets.forEachIndexed { index, sheet ->
                writeEntry(zip, "xl/worksheets/sheet${index + 1}.xml", buildSheetXml(sheet))
            }
        }
        return out.toByteArray()
    }

    private fun writeEntry(zip: ZipOutputStream, path: String, content: String) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(content.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()
    }

    private fun sanitizeSheetName(raw: String, fallbackIndex: Int): String {
        val cleaned = raw
            .replace(Regex("""[\\/*?:\[\]]"""), " ")
            .trim()
            .ifBlank { "Sheet$fallbackIndex" }
        return if (cleaned.length > 31) cleaned.substring(0, 31).trim() else cleaned
    }

    private fun buildContentTypesXml(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
        append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
        append("""<Default Extension="xml" ContentType="application/xml"/>""")
        append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
        append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        for (i in 1..sheetCount) {
            append("""<Override PartName="/xl/worksheets/sheet$i.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        }
        append("</Types>")
    }

    private fun buildRootRelsXml(): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        append("""<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>""")
        append("</Relationships>")
    }

    private fun buildWorkbookXml(sheets: List<ExcelSheet>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" """)
        append("""xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""")
        append("<sheets>")
        sheets.forEachIndexed { idx, sheet ->
            val id = idx + 1
            append("""<sheet name="${escapeXmlAttr(sheet.name)}" sheetId="$id" r:id="rId$id"/>""")
        }
        append("</sheets>")
        append("</workbook>")
    }

    private fun buildWorkbookRelsXml(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        for (i in 1..sheetCount) {
            append("""<Relationship Id="rId$i" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$i.xml"/>""")
        }
        val stylesRid = sheetCount + 1
        append("""<Relationship Id="rId$stylesRid" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
        append("</Relationships>")
    }

    private fun buildStylesXml(): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        // Fonts: 0 = regular, 1 = bold dark header
        append("""<fonts count="2">""")
        append("""<font><sz val="11"/><name val="Calibri"/></font>""")
        append("""<font><b/><sz val="11"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>""")
        append("</fonts>")
        // Fills: 0 = none, 1 = gray125 (required), 2 = dark slate blue header fill
        append("""<fills count="3">""")
        append("""<fill><patternFill patternType="none"/></fill>""")
        append("""<fill><patternFill patternType="gray125"/></fill>""")
        append("""<fill><patternFill patternType="solid"><fgColor rgb="FF1F2937"/><bgColor indexed="64"/></patternFill></fill>""")
        append("</fills>")
        append("""<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>""")
        append("""<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""")
        // cellXfs: 0 = default wrap off, 1 = bold tinted header
        append("""<cellXfs count="2">""")
        append("""<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>""")
        append("""<xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1" applyAlignment="1"><alignment vertical="center"/></xf>""")
        append("</cellXfs>")
        append("</styleSheet>")
    }

    private fun buildSheetXml(sheet: ExcelSheet): String = buildString {
        val colCount = maxOf(1, sheet.headers.size)
        val colWidths = IntArray(colCount) { idx ->
            val headerLen = sheet.headers.getOrNull(idx)?.length ?: 10
            var maxLen = headerLen
            for (row in sheet.rows) {
                val cellLen = row.getOrNull(idx)?.length ?: 0
                if (cellLen > maxLen) maxLen = cellLen
            }
            (maxLen + 3).coerceIn(12, 48)
        }

        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        append("""<sheetViews><sheetView workbookViewId="0">""")
        append("""<pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/>""")
        append("""</sheetView></sheetViews>""")
        append("<cols>")
        for (i in 0 until colCount) {
            val colNum = i + 1
            append("""<col min="$colNum" max="$colNum" width="${colWidths[i]}" customWidth="1"/>""")
        }
        append("</cols>")
        append("<sheetData>")

        // Row 1: Styled Header
        append("""<row r="1" ht="20" customHeight="1">""")
        sheet.headers.forEachIndexed { colIdx, text ->
            val ref = "${columnLetter(colIdx)}1"
            append("""<c r="$ref" s="1" t="inlineStr"><is><t xml:space="preserve">${escapeXmlText(text)}</t></is></c>""")
        }
        append("</row>")

        // Data Rows
        sheet.rows.forEachIndexed { rowIdx, row ->
            val excelRow = rowIdx + 2
            append("""<row r="$excelRow">""")
            for (colIdx in 0 until colCount) {
                val value = row.getOrNull(colIdx).orEmpty()
                if (value.isNotEmpty()) {
                    val ref = "${columnLetter(colIdx)}$excelRow"
                    append("""<c r="$ref" t="inlineStr"><is><t xml:space="preserve">${escapeXmlText(value)}</t></is></c>""")
                }
            }
            append("</row>")
        }

        append("</sheetData>")
        val lastCol = columnLetter(colCount - 1)
        val lastRow = (sheet.rows.size + 1).coerceAtLeast(1)
        append("""<autoFilter ref="A1:$lastCol$lastRow"/>""")
        append("</worksheet>")
    }

    private fun columnLetter(zeroBasedIndex: Int): String {
        var idx = zeroBasedIndex
        val sb = StringBuilder()
        while (idx >= 0) {
            val rem = idx % 26
            sb.append(('A'.code + rem).toChar())
            idx = (idx / 26) - 1
        }
        return sb.reverse().toString()
    }

    private fun escapeXmlText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            // Strip illegal XML 1.0 control characters while preserving tabs/newlines.
            if (ch == '\t' || ch == '\n' || ch == '\r' || ch.code >= 0x20) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    else -> sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    private fun escapeXmlAttr(raw: String): String =
        escapeXmlText(raw)
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}

package com.duit.privacy

import org.springframework.web.util.HtmlUtils
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes expenses as an Excel file, which Google converts to a Sheet. A CSV can't hold filters, colours or real dates. */
object ExpenseSheet {
    private enum class Font(val size: Int, val colour: String, val bold: Boolean = false) {
        BODY(10, "1C1B19"), HEADER(10, "FFFFFF", bold = true), TITLE(13, "0A4540", bold = true),
        STRONG(10, "0A4540", bold = true), QUIET(10, "57534C")
    }

    private const val MONEY = 4 // Excel's built-in #,##0.00
    private const val DAY_AND_TIME = 164
    private const val MONTH_ONLY = 165

    private enum class Style(
        val font: Font,
        val fill: String? = null,
        val align: String = "left",
        val format: Int = 0,
        val underline: Boolean = true,
        val category: String? = null
    ) {
        PLAIN(Font.BODY, underline = false),
        TITLE(Font.TITLE, "E2EEEA", underline = false),
        TOTAL_LABEL(Font.STRONG, "E2EEEA", "right", underline = false),
        TOTAL(Font.TITLE, "E2EEEA", "right", MONEY, underline = false),
        HEADER(Font.HEADER, "0E5A52", underline = false),
        HEADER_CENTRE(Font.HEADER, "0E5A52", "center", underline = false),
        HEADER_RIGHT(Font.HEADER, "0E5A52", "right", underline = false),
        DATE(Font.BODY, format = DAY_AND_TIME),
        MONTH(Font.BODY, format = MONTH_ONLY),
        TEXT(Font.BODY),
        AMOUNT(Font.STRONG, "F3F8F6", "right", MONEY),
        QUIET(Font.QUIET),
        QUIET_CENTRE(Font.QUIET, align = "center"),
        QUIET_AMOUNT(Font.QUIET, align = "right", format = MONEY),
        FOOD(Font.BODY, "FDE3D3", category = "Food & Dining"),
        TRANSPORT(Font.BODY, "DDEBFA", category = "Transport"),
        SHOPPING(Font.BODY, "F9DDE9", category = "Shopping"),
        ENTERTAINMENT(Font.BODY, "E9E0F6", category = "Entertainment"),
        HEALTH(Font.BODY, "FAD9D9", category = "Health & Medical"),
        UTILITIES(Font.BODY, "FFF0C2", category = "Utilities"),
        SALARY(Font.BODY, "D9F0DC", category = "Salary"),
        INVESTMENT(Font.BODY, "D5EFEF", category = "Investment"),
        TRANSFER(Font.BODY, "E3E6EA", category = "Transfer"),
        OTHER(Font.BODY, "EFECE5", category = "Other")
    }

    private class Column(val title: String, val width: Int, val header: Style = Style.HEADER)

    private val COLUMNS = listOf(
        Column("Date", 20), Column("Month", 12), Column("Merchant", 30), Column("Category", 20),
        Column("Amount (MYR)", 17, Style.HEADER_RIGHT), Column("Source", 14, Style.HEADER_CENTRE), Column("Description", 52),
        Column("Original amount", 19, Style.HEADER_RIGHT), Column("Currency", 13, Style.HEADER_CENTRE)
    )

    private const val FIRST_ROW = 3
    private val DAY_ZERO = LocalDateTime.of(1899, 12, 30, 0, 0)
    private val NOT_XML = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")
    private const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val RELATIONS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val PACKAGE = "http://schemas.openxmlformats.org/package/2006"
    private const val CONTENT = "application/vnd.openxmlformats-officedocument.spreadsheetml"

    /** [expenses] arrive oldest first. The Sheet shows the newest first, like the app. */
    fun xlsx(expenses: List<ExportTransaction>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun part(name: String, xml: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>$xml".toByteArray())
                zip.closeEntry()
            }
            part(
                "[Content_Types].xml",
                "<Types xmlns=\"$PACKAGE/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Override PartName=\"/xl/workbook.xml\" ContentType=\"$CONTENT.sheet.main+xml\"/>" +
                    "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"$CONTENT.worksheet+xml\"/>" +
                    "<Override PartName=\"/xl/styles.xml\" ContentType=\"$CONTENT.styles+xml\"/></Types>"
            )
            part(
                "_rels/.rels",
                "<Relationships xmlns=\"$PACKAGE/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"$RELATIONS/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>"
            )
            part(
                "xl/_rels/workbook.xml.rels",
                "<Relationships xmlns=\"$PACKAGE/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"$RELATIONS/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                    "<Relationship Id=\"rId2\" Type=\"$RELATIONS/styles\" Target=\"styles.xml\"/></Relationships>"
            )
            part(
                "xl/workbook.xml",
                "<workbook xmlns=\"$MAIN\" xmlns:r=\"$RELATIONS\"><sheets><sheet name=\"Expenses\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"
            )
            part("xl/styles.xml", styles())
            part("xl/worksheets/sheet1.xml", worksheet(expenses))
        }
        return output.toByteArray()
    }

    private fun worksheet(expenses: List<ExportTransaction>) = buildString {
        val lastRow = expenses.size + 2
        append("<worksheet xmlns=\"$MAIN\"><sheetViews><sheetView showGridLines=\"0\" workbookViewId=\"0\">")
        append("<pane ySplit=\"2\" topLeftCell=\"A$FIRST_ROW\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews><cols>")
        COLUMNS.forEachIndexed { index, column ->
            append("<col min=\"${index + 1}\" max=\"${index + 1}\" width=\"${column.width}\" customWidth=\"1\"/>")
        }
        append("</cols><sheetData><row r=\"1\" ht=\"30\" customHeight=\"1\">")
        for (column in 'A'..'I') when (column) {
            'A' -> text("A1", Style.TITLE, "Duit expenses")
            'D' -> text("D1", Style.TOTAL_LABEL, "Total shown")
            'E' -> {
                val sum = expenses.fold(BigDecimal.ZERO) { sum, expense -> sum + expense.amountMyr }.toPlainString()
                // 109 adds only the rows that a filter leaves on screen.
                append("<c r=\"E1\" s=\"${Style.TOTAL.ordinal}\"><f>SUBTOTAL(109,E$FIRST_ROW:E${maxOf(lastRow, FIRST_ROW)})</f><v>$sum</v></c>")
            }
            else -> text("${column}1", Style.TITLE, null)
        }
        append("</row><row r=\"2\" ht=\"26\" customHeight=\"1\">")
        COLUMNS.forEachIndexed { index, column -> text("${'A' + index}2", column.header, column.title) }
        append("</row>")
        expenses.asReversed().forEachIndexed { index, expense ->
            val row = FIRST_ROW + index
            val at = expense.occurredAt.atZone(DriveExportService.ZONE).toLocalDateTime()
            append("<row r=\"$row\" ht=\"21\" customHeight=\"1\">")
            number("A$row", Style.DATE, serial(at))
            number("B$row", Style.MONTH, serial(at.toLocalDate().withDayOfMonth(1).atStartOfDay()))
            text("C$row", Style.TEXT, expense.merchant)
            text("D$row", expense.category?.let { name -> Style.entries.find { it.category == name } } ?: Style.TEXT, expense.category)
            number("E$row", Style.AMOUNT, expense.amountMyr.toPlainString())
            text("F$row", Style.QUIET_CENTRE, expense.source.replaceFirstChar(Char::uppercase))
            text("G$row", Style.QUIET, expense.description)
            number("H$row", Style.QUIET_AMOUNT, expense.amount.toPlainString())
            text("I$row", Style.QUIET_CENTRE, expense.currency)
            append("</row>")
        }
        append("</sheetData><autoFilter ref=\"A2:I$lastRow\"/></worksheet>")
    }

    /** Days since Excel's day zero, so dates sort and filter as dates. */
    private fun serial(at: LocalDateTime) = (ChronoUnit.SECONDS.between(DAY_ZERO, at) / 86_400.0).toString()

    private fun StringBuilder.number(cell: String, style: Style, value: String) {
        append("<c r=\"$cell\" s=\"${style.ordinal}\"><v>$value</v></c>")
    }

    private fun StringBuilder.text(cell: String, style: Style, value: String?) {
        val safe = HtmlUtils.htmlEscape(CsvSecurity.protect(value.orEmpty()).replace(NOT_XML, ""), "UTF-8")
        append("<c r=\"$cell\" s=\"${style.ordinal}\" t=\"inlineStr\"><is><t xml:space=\"preserve\">$safe</t></is></c>")
    }

    private fun styles() = buildString {
        val fills = Style.entries.mapNotNull { it.fill }.distinct()
        append("<styleSheet xmlns=\"$MAIN\"><numFmts count=\"2\"><numFmt numFmtId=\"$DAY_AND_TIME\" formatCode=\"d mmm yyyy, hh:mm\"/>")
        append("<numFmt numFmtId=\"$MONTH_ONLY\" formatCode=\"mmm yyyy\"/></numFmts><fonts count=\"${Font.entries.size}\">")
        Font.entries.forEach {
            append("<font>${if (it.bold) "<b/>" else ""}<sz val=\"${it.size}\"/><color rgb=\"FF${it.colour}\"/><name val=\"Arial\"/></font>")
        }
        // The file format reserves the first two fills.
        append("</fonts><fills count=\"${fills.size + 2}\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill>")
        fills.forEach { append("<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF$it\"/></patternFill></fill>") }
        append("</fills><borders count=\"2\"><border/><border><left/><right/><top/><bottom style=\"thin\"><color rgb=\"FFE4E0D7\"/></bottom></border></borders>")
        append("<cellStyleXfs count=\"1\"><xf/></cellStyleXfs><cellXfs count=\"${Style.entries.size}\">")
        Style.entries.forEach {
            val fill = if (it.fill == null) 0 else fills.indexOf(it.fill) + 2
            append("<xf numFmtId=\"${it.format}\" fontId=\"${it.font.ordinal}\" fillId=\"$fill\" borderId=\"${if (it.underline) 1 else 0}\" xfId=\"0\" ")
            append("applyNumberFormat=\"1\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\">")
            append("<alignment horizontal=\"${it.align}\" vertical=\"center\"/></xf>")
        }
        append("</cellXfs></styleSheet>")
    }
}

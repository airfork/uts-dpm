package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportRow
import com.tunjicus.utsdpm.helpers.ColumnWidth
import com.tunjicus.utsdpm.helpers.FormatHelpers
import java.io.ByteArrayOutputStream
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.poi.ss.SpreadsheetVersion.EXCEL2007
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.util.AreaReference
import org.apache.poi.ss.util.CellReference
import org.apache.poi.xssf.streaming.GZIPSheetDataWriter
import org.apache.poi.xssf.streaming.SXSSFWorkbook
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
class ReportWorkbook {
  companion object {
    const val MAX_BYTES = 16 * 1024 * 1024

    private data class Column(val name: String, val width: Int, val value: ReportRow.() -> Any?)

    private val first = Column("First Name", ColumnWidth.LARGE) { firstName }
    private val last = Column("Last Name", ColumnWidth.LARGE) { lastName }
    private val points = Column("Points", ColumnWidth.SMALL) { points }
    private val users = listOf(
        last, first, points,
        Column("Manager", ColumnWidth.LARGE) { manager },
        Column("User ID", ColumnWidth.MEDIUM) { id.toString() },
    )
    private val dpms = listOf(
        first, last,
        Column("Block", ColumnWidth.MEDIUM) { block },
        Column("Location", ColumnWidth.MEDIUM) { location },
        Column("Start Time", ColumnWidth.MEDIUM) { start },
        Column("End Time", ColumnWidth.MEDIUM) { end },
        Column("Date", ColumnWidth.MEDIUM) { service?.let(FormatHelpers::outboundDpmDate) },
        Column("Type", ColumnWidth.EXTRA_LARGE) { type },
        points,
        Column("Notes", ColumnWidth.NOTES) { notes },
        Column("Status", ColumnWidth.STATUS) { if (status == "Pending") "Not looked at" else status },
        Column("Created", ColumnWidth.LARGE) {
          created?.let { FormatHelpers.createdAtExcel(it.atZone(TimeService.ZONE_ID)) }
        },
        Column("Created By", ColumnWidth.LARGE) { submitter },
        Column("Driver ID", ColumnWidth.MEDIUM) { id.toString() },
        Column("Submitter ID", ColumnWidth.MEDIUM) { submitterId?.toString() },
    )

    private fun layout(report: String) = when (report) {
      "DPMS" -> dpms
      "USERS" -> users
      else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    }

    fun columns(report: String): List<String> = layout(report).map { it.name }

    private fun tooLarge(): Nothing = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY)
  }

  fun generate(report: String, rows: List<ReportRow>): ByteArray {
    val columns = layout(report)
    if (rows.isEmpty() || rows.size >= EXCEL2007.maxRows) tooLarge()
    // Validate before opening any sheet files. Excel limits line feeds as well as text length.
    for (row in rows) {
      for (column in columns) {
        val text = column.value(row) as? String ?: continue
        if (text.length > EXCEL2007.maxTextLength || text.count { it == '\n' } > 253) tooLarge()
      }
    }

    return LiteralWorkbook().use { book ->
      book.setZip64Mode(Zip64Mode.AsNeeded)
      val sheet = book.createSheet(if (report == "DPMS") "DPMs" else "Users")
      sheet.createFreezePane(if (report == "DPMS") 2 else 0, 1)
      val styles = Styles(book.xssfWorkbook)
      val header = sheet.createRow(0)
      header.heightInPoints = 24f
      columns.forEachIndexed { i, column ->
        sheet.setColumnWidth(i, column.width)
        header.createCell(i).apply {
          cellStyle = styles.header
          setCellValue(column.name)
        }
      }

      // The XSSF template cannot see the streamed header. Keep table metadata in sync explicitly.
      val range = AreaReference(CellReference(0, 0), CellReference(rows.size, columns.lastIndex), EXCEL2007)
      val table = book.xssfWorkbook.getSheetAt(0).createTable(range)
      table.columns.forEachIndexed { i, column -> column.name = columns[i].name }
      table.ctTable.addNewAutoFilter().ref = range.formatAsString()

      rows.forEachIndexed { index, record ->
        val row = sheet.createRow(index + 1)
        columns.forEachIndexed { i, column ->
          val cell = row.createCell(i)
          cell.cellStyle = if (column === points) styles.signed[index % 2] else styles.text[index % 2]
          when (val value = column.value(record)) {
            null -> cell.setBlank()
            is Int -> cell.setCellValue(value.toDouble())
            is String -> cell.setCellValue(value)
            else -> error("Invalid report column type")
          }
        }
      }
      val output = LimitedOutput()
      book.write(output)
      output.toByteArray()
    }
  }

  private class Styles(book: XSSFWorkbook) {
    private fun color(rgb: String) = XSSFColor().apply { argbHex = "FF$rgb" }

    private val bodyFont = book.createFont().apply {
      fontName = "Arial"
      fontHeightInPoints = 12
    }
    val header = book.createCellStyle().apply {
      setFont(book.createFont().apply {
        fontName = "Arial"
        fontHeightInPoints = 12
        bold = true
        setColor(color("FFFFFF"))
      })
      verticalAlignment = VerticalAlignment.CENTER
      fillPattern = FillPatternType.SOLID_FOREGROUND
      setFillForegroundColor(color("232D4B"))
      borderBottom = BorderStyle.MEDIUM
      setBottomBorderColor(color("E57200"))
    }
    val text = listOf("FFFFFF", "EFF4FA").map { background ->
      book.createCellStyle().apply {
        setFont(bodyFont)
        verticalAlignment = VerticalAlignment.TOP
        wrapText = true
        fillPattern = FillPatternType.SOLID_FOREGROUND
        setFillForegroundColor(color(background))
      }
    }
    val signed = text.map { style ->
      book.createCellStyle().apply {
        cloneStyleFrom(style)
        dataFormat = book.createDataFormat().getFormat("+0;-0;0")
      }
    }
  }

  // Discard overflow while letting POI finish the ZIP. Throwing from write can be
  // masked by an unclosed archive entry during POI cleanup.
  private class LimitedOutput : ByteArrayOutputStream(8192) {
    private var overflow = false

    override fun write(b: Int) {
      if (count >= MAX_BYTES) overflow = true
      if (!overflow) super.write(b)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
      if (length > MAX_BYTES - count) overflow = true
      if (!overflow) super.write(bytes, offset, length)
    }

    override fun toByteArray(): ByteArray {
      if (overflow) tooLarge()
      return super.toByteArray()
    }
  }

  private class LiteralWorkbook : SXSSFWorkbook() {
    override fun createSheetDataWriter() = object : GZIPSheetDataWriter() {
      // Inline strings interpret _xHHHH_ as a code unit. Escape literal prefixes and XML
      // controls here, after POI validates the original cell length and before XML escaping.
      override fun outputEscapedString(s: String) {
        super.outputEscapedString(escapes.replace(s) {
          "_x" + it.value.single().code.toString(16).uppercase().padStart(4, '0') + "_"
        })
      }
    }

    companion object {
      private const val controls = "\u0000-\u0008\u000B\u000C\u000E-\u001F\uFFFE\uFFFF"
      private val escapes = Regex("_(?=x[0-9a-fA-F]{4}[_$controls])|[$controls]")
    }
  }
}

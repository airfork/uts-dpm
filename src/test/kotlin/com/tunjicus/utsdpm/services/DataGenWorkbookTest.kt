package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.ReportRow
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.Random
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.util.DefaultTempFileCreationStrategy
import org.apache.poi.util.TempFile
import org.apache.poi.xssf.usermodel.XSSFCell
import org.apache.poi.xssf.usermodel.XSSFSheet
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.server.ResponseStatusException

class DataGenWorkbookTest {
  private val workbook = ReportWorkbook()
  private val event = ReportRow(
      id = Int.MAX_VALUE, firstName = "Jay", lastName = "Ng", points = 2,
      block = "0007", location = "OFF", start = "0005", end = "0315",
      service = LocalDate.of(2026, 3, 8), type = "Original type",
      notes = "Review", status = "Pending", created = Instant.parse("2026-03-09T03:59:59Z"),
      submitter = "Original Author", submitterId = 18,
  )

  @Test
  fun dpmHistoryUsesRecordedLabelsLegacyDatesAndAllDispositions() {
    val statuses = listOf("Pending", "Approved", "Denied", "Reversed", "Closed", "Hidden",
        "Closed · reason unavailable")
    val records = statuses.map { event.copy(status = it) } +
        event.copy(submitter = null) + event.copy(submitter = null, submitterId = null, points = null)
    read("DPMS", records) { sheet ->
      checkTable(sheet, "DPMS", "DPMs", "A1:O10", 2,
          listOf("First Name", "Last Name", "Block", "Location", "Start Time", "End Time", "Date",
              "Type", "Points", "Notes", "Status", "Created", "Created By", "Driver ID", "Submitter ID"),
          listOf(7000, 7000, 5000, 5000, 5000, 5000, 5000, 14000, 4000, 17000, 9000, 7000, 7000, 5000, 5000))
      val first = sheet.getRow(1)
      assertThat(first.map { DataFormatter(Locale.US).formatCellValue(it) }).containsExactly(
          "Jay", "Ng", "0007", "OFF", "0005", "0315", "03/08/2026", "Original type", "+2",
          "Review", "Not looked at", "03/08/2026 23:59", "Original Author", "2147483647", "18")
      for (i in listOf(2, 4, 5, 6, 11, 13, 14)) {
        assertThat(first.getCell(i).cellType).isEqualTo(CellType.STRING)
      }
      assertThat(first.getCell(9).cellStyle.wrapText).isTrue()
      assertThat((2..7).map { sheet.getRow(it).getCell(10).stringCellValue }).isEqualTo(statuses.drop(1))
      assertThat(sheet.getRow(8).getCell(12).cellType).isEqualTo(CellType.BLANK)
      assertThat(sheet.getRow(8).getCell(14).stringCellValue).isEqualTo("18")
      for (i in listOf(8, 12, 14)) {
        assertThat(sheet.getRow(9).getCell(i).cellType).isEqualTo(CellType.BLANK)
      }
    }
  }

  @Test
  fun userBalancesDistinguishDuplicateNamesPreserveOrderAndLeaveUnavailableCellsBlank() {
    val rows = listOf(event.copy(manager = "Kim Blake"), event.copy(id = 13, points = null))
    read("USERS", rows) { sheet ->
      checkTable(sheet, "USERS", "Users", "A1:E3", 0,
          listOf("Last Name", "First Name", "Points", "Manager", "User ID"),
          listOf(7000, 7000, 4000, 7000, 5000))
      val first = sheet.getRow(1)
      val second = sheet.getRow(2)
      assertThat(first.map { DataFormatter(Locale.US).formatCellValue(it) })
          .containsExactly("Ng", "Jay", "+2", "Kim Blake", "2147483647")
      assertThat(first.getCell(4).cellType).isEqualTo(CellType.STRING)
      assertThat(second.getCell(4).stringCellValue).isEqualTo("13")
      assertThat(second.getCell(2).cellType).isEqualTo(CellType.BLANK)
      assertThat(second.getCell(3).cellType).isEqualTo(CellType.BLANK)
    }
  }

  @Test
  fun bothReportsRetainExactSignedIntegerAmountsIncludingZero() {
    val amounts = listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
    for ((report, index) in listOf("DPMS" to 8, "USERS" to 2)) {
      read(report, amounts.map { event.copy(points = it) }) { sheet ->
        val cells = amounts.indices.map { sheet.getRow(it + 1).getCell(index) }
        cells.zip(amounts).forEach { (cell, amount) ->
          assertThat(cell.cellType).isEqualTo(CellType.NUMERIC)
          assertThat(cell.numericCellValue).isEqualTo(amount.toDouble())
        }
        val formatter = DataFormatter(Locale.US)
        assertThat(cells.map { formatter.formatCellValue(it) })
            .containsExactly("-2147483648", "-1", "0", "+1", "+2147483647")
      }
    }
  }

  @Test
  fun literalTextSurvivesInlineStringsAndStreamingAcrossTheRowWindow() {
    val notes = listOf("=1+2", "+SUM(A1:A2)", "-1", "@Name", "https://example.invalid",
        "  \t\r\n<literal> & 'text'\n🚍\r ", "_x0041_x0042_ _x000D_ _x005f_ _xFFFF_",
        "control\u000Btext", "_x1234\u000B", "_x000A_".padEnd(32767, 'z')) + List(120) { "Note $it" }
    read("DPMS", notes.map { event.copy(firstName = "=9", type = "@Duty", notes = it) }) { sheet ->
      notes.forEachIndexed { i, note ->
        val row = sheet.getRow(i + 1)
        literal(row.getCell(0), "=9")
        literal(row.getCell(7), "@Duty")
        literal(row.getCell(9), note)
      }
    }
    read("USERS", listOf(event.copy(manager = "_x000D_"))) { sheet ->
      literal(sheet.getRow(1).getCell(3), "_x000D_")
    }
  }

  @Test
  fun preservesUpToExcelsLineFeedLimit() {
    val note = "row\r\n".repeat(253)
    read("DPMS", listOf(event.copy(notes = note))) { sheet -> literal(sheet.getRow(1).getCell(9), note) }
    tooLarge { workbook.generate("DPMS", listOf(event.copy(notes = note + "\n"))) }
  }

  @Test
  fun refusesExcelOverflowAndCleansUpAfterSuccessAndFailure(@TempDir temp: File) {
    TempFile.withStrategy(DefaultTempFileCreationStrategy(temp)) {
      val rows = List(120) { event }
      workbook.generate("DPMS", rows)
      assertThat(temp.listFiles()).isEmpty()
      tooLarge { workbook.generate("DPMS", rows + event.copy(notes = "z".repeat(32768))) }
      assertThat(temp.listFiles()).isEmpty()
      tooLarge { workbook.generate("USERS", Collections.nCopies(1048576, event)) }
    }
  }

  @Test
  fun stopsWhenCompressedOutputExceedsSixteenMiB(@TempDir temp: File) {
    val random = Random(557)
    val rows = List(720) {
      event.copy(notes = Base64.getEncoder().encodeToString(ByteArray(24000).also(random::nextBytes)))
    }
    TempFile.withStrategy(DefaultTempFileCreationStrategy(temp)) {
      tooLarge { workbook.generate("DPMS", rows) }
      assertThat(temp.listFiles()).isEmpty()
    }
  }

  private fun tooLarge(render: () -> Unit) {
    assertThat(assertThrows<ResponseStatusException> { render() }.statusCode.value()).isEqualTo(422)
  }

  private fun literal(cell: XSSFCell, expected: String) {
    assertThat(cell.cellType).isEqualTo(CellType.STRING)
    assertThat(cell.stringCellValue).isEqualTo(expected)
  }

  private fun read(report: String, rows: List<ReportRow>, check: (XSSFSheet) -> Unit) {
    XSSFWorkbook(workbook.generate(report, rows).inputStream()).use { book ->
      assertThat(book.numberOfSheets).isEqualTo(1)
      val sheet = book.getSheetAt(0)
      assertThat(sheet.lastRowNum).isEqualTo(rows.size)
      assertThat(sheet.hyperlinkList).isEmpty()
      sheet.forEach { row -> row.forEach { assertThat(it.cellType).isNotEqualTo(CellType.FORMULA) } }
      check(sheet)
    }
  }

  private fun checkTable(
      sheet: XSSFSheet, report: String, name: String, range: String, frozen: Int,
      columns: List<String>, widths: List<Int>,
  ) {
    assertThat(sheet.sheetName).isEqualTo(name)
    assertThat(ReportWorkbook.columns(report)).isEqualTo(columns)
    assertThat(sheet.getRow(0).map { it.stringCellValue }).isEqualTo(columns)
    assertThat(columns.indices.map(sheet::getColumnWidth)).isEqualTo(widths)
    val table = sheet.tables.single()
    assertThat(table.columns.map { it.name }).isEqualTo(columns)
    assertThat(table.ctTable.ref).isEqualTo(range)
    assertThat(table.ctTable.autoFilter.ref).isEqualTo(range)
    val pane = sheet.paneInformation
    assertThat(pane.isFreezePane).isTrue()
    assertThat(pane.horizontalSplitPosition.toInt()).isEqualTo(1)
    assertThat(pane.verticalSplitPosition.toInt()).isEqualTo(frozen)
    for (i in columns.indices) {
      val header = sheet.getRow(0).getCell(i).cellStyle
      assertThat(header.fillPattern).isEqualTo(FillPatternType.SOLID_FOREGROUND)
      assertThat(header.fillForegroundXSSFColor.argbHex).isEqualTo("FF232D4B")
      assertThat(header.font.bold).isTrue()
      assertThat(header.font.xssfColor.argbHex).isEqualTo("FFFFFFFF")
      assertThat(header.borderBottom).isNotEqualTo(BorderStyle.NONE)
      assertThat(header.bottomBorderXSSFColor.argbHex).isEqualTo("FFE57200")
      assertThat(sheet.getRow(1).getCell(i).cellStyle.fillForegroundXSSFColor.argbHex).isEqualTo("FFFFFFFF")
      assertThat(sheet.getRow(2).getCell(i).cellStyle.fillForegroundXSSFColor.argbHex).isEqualTo("FFEFF4FA")
    }
  }
}

package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.paired.PairedServer
import java.io.File
import java.net.http.HttpClient
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.system.measureTimeMillis
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate

// Copy only to a disposable test checkout. Measurements include the test
// classpath, HTTP loopback, the JDBC pool and coverage instrumentation.
class ExportLoadTest {
  @Test
  fun measure() {
    PairedServer(0).use { server ->
      server.start()
      val db = server.context.getBean(JdbcTemplate::class.java)
      HttpClient.newHttpClient().use { client ->
        val api = ReportHttp(server, client)
        val token = api.token("analyst@example.invalid")
        val runtime = Runtime.getRuntime()
        val poi = File(System.getProperty("java.io.tmpdir"), "poifiles")
        fun temporaryBytes() = poi.listFiles()?.sumOf { it.length() } ?: 0L
        check(temporaryBytes() == 0L)
        for (additional in listOf(4000, 16000)) {
          db.update("""
            INSERT INTO user_dpms (create_id,user_id,block,date,dpm_id,points,notes,
                                   created_at,approved,start_time,end_time)
            SELECT 5, 10, 'TEST'||n, DATE '2026-11-02', 3, 2,
                   repeat(md5(n::text),4), TIMESTAMPTZ '2026-12-25 11:45-05'
                   - n*interval '1 minute', true, '10:00', '13:00'
            FROM generate_series(1, ?) n
          """, additional)
          val rows = db.queryForObject("SELECT count(*) FROM user_dpms", Int::class.java)
          val started = System.nanoTime()
          val preview = api.preview(token, ALL_DPMS)
          check(preview["count"].intValue() == rows)
          val captured = System.nanoTime()
          val timings = mutableListOf<Long>()
          var heap = 0L
          var temporary = 0L
          Executors.newSingleThreadExecutor().use { worker ->
            val future = worker.submit(java.util.concurrent.Callable { api.download(token, preview) })
            while (!future.isDone) {
              temporary = maxOf(temporary, temporaryBytes())
              heap = maxOf(heap, runtime.totalMemory() - runtime.freeMemory())
              timings.add(measureTimeMillis {
                check(db.update("UPDATE users SET points=points WHERE id=8") == 1)
              })
              Thread.sleep(15)
            }
            val result = future.get(1, TimeUnit.SECONDS)
            val end = System.nanoTime()
            check(result.statusCode() == 200)
            check(timings.isNotEmpty())
            check(temporaryBytes() == 0L)
            val data = result.body()
            ZipInputStream(data.inputStream()).use { zip ->
              while (requireNotNull(zip.nextEntry).name != "xl/worksheets/sheet1.xml") zip.closeEntry()
              val lines = zip.bufferedReader().useLines { lines ->
                lines.sumOf { line -> Regex("<row ").findAll(line).count() }
              }
              check(lines == rows + 1)
            }
            println("LOAD rows=$rows bytes=${data.size} previewMs=${(captured-started)/1000000} " +
                "downloadWindowMs=${(end-captured)/1000000} writes=${timings.size} " +
                "maxWriteMs=${timings.max()} sampledJvmUsedBytes=$heap sampledPoiBytes=$temporary")
          }
        }
      }
    }
  }
}

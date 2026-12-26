package com.tunjicus.utsdpm.paired

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path

// Additional guard for the HTTP clients used by the production transports.
internal object LoopbackOnly : ProxySelector() {
  override fun select(uri: URI): List<Proxy> {
    require(uri.host in listOf("127.0.0.1", "localhost", "[::1]")) { "External connection refused" }
    return listOf(Proxy.NO_PROXY)
  }

  override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = throw ioe
}

// No control controller, HTTP listener, or production profile switch. paired.sh sets umask 077.
fun main(args: Array<String>) {
  require(args.isEmpty())
  ProxySelector.setDefault(LoopbackOnly)
  val path = Path.of("target/paired.sock")
  ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
    socket.bind(UnixDomainSocketAddress.of(path))
    path.toFile().deleteOnExit()
    PairedServer().use { server ->
      server.start()
      println("Paired API ready on 127.0.0.1:8080")
      while (true) {
        socket.accept().use request@{ client ->
          val command = Channels.newReader(client, Charsets.UTF_8).buffered().readLine()
          when (command) {
            "legacy-day" -> server.legacyDay()
            "feed-default", "feed-empty", "feed-large", "feed-change",
            "feed-malformed", "feed-offline", "feed-duplicate" -> server.feed.mode = command
            "ready" -> server.ready()
            "restart" -> server.restart()
            "mixed-mail" -> server.mail.simulateMixedResults()
            "advance-hour" -> server.advanceHour()
            "reset" -> server.restart(reset = true)
            "drain", "mail", "facts" -> server.drain()
            "stop" -> server.close()
            else -> return@request
          }
          val reply = when (command) {
            "mail" -> ObjectMapper().writeValueAsString(server.mail)
            "facts" -> ObjectMapper().writeValueAsString(server.facts())
            else -> """{"schema":8,"fixture":8,"mail":${server.mail.size}}"""
          }
          Channels.newWriter(client, Charsets.UTF_8).apply { write(reply); flush() }
          if (command == "stop") return
        }
      }
    }
  }
}

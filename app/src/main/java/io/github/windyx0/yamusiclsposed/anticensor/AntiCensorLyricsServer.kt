package io.github.windyx0.yamusiclsposed.anticensor

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

object AntiCensorLyricsServer {
    private const val TAG = "YaMusicLsposed"
    private const val MAX_ENTRIES = 200

    private val store = ConcurrentHashMap<String, ByteArray>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var port: Int = -1

    @Synchronized
    fun ensureStarted(): Int {
        if (port > 0 && serverSocket?.isClosed == false) return port
        return try {
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            port = socket.localPort
            Thread({
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Throwable) {
                        if (socket.isClosed) break
                        continue
                    }
                    handleClient(client)
                }
            }, "fkc-lyrics-srv").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "AntiCensorLyricsServer: started on 127.0.0.1:$port")
            port
        } catch (t: Throwable) {
            Log.e(TAG, "AntiCensorLyricsServer: failed to start: ${t.message}")
            -1
        }
    }

    fun register(key: String, content: String): String? {
        val boundPort = ensureStarted()
        if (boundPort <= 0) return null
        if (store.size > MAX_ENTRIES) {
            store.clear()
        }
        store[key] = content.toByteArray(Charsets.UTF_8)
        return "http://127.0.0.1:$boundPort/lyrics/$key"
    }

    fun clear() {
        store.clear()
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(' ')
            val rawPath = parts.getOrNull(1)?.substringBefore('?') ?: ""
            val key = if (rawPath.startsWith("/lyrics/")) rawPath.substring("/lyrics/".length) else ""
            val body = if (key.isNotEmpty()) store[key] else null

            val out = client.getOutputStream()
            if (body != null) {
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: text/plain; charset=utf-8\r\n")
                    append("Content-Length: ").append(body.size).append("\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                out.write(headers)
                out.write(body)
            } else {
                val notFound = ("HTTP/1.1 404 Not Found\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                out.write(notFound)
            }
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try {
                client.close()
            } catch (_: Throwable) {
            }
        }
    }
}

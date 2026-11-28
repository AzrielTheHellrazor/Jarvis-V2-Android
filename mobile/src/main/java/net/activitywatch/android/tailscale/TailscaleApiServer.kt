package net.activitywatch.android.tailscale

import android.content.Context
import android.util.Log
import net.activitywatch.android.ServerPort
import net.activitywatch.android.ensureDashboardApiKey
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val TAG = "TailscaleApiServer"
private const val CLIENT_SOCKET_TIMEOUT_MS = 15_000
private const val UPSTREAM_CONNECT_TIMEOUT_MS = 5_000
private const val UPSTREAM_READ_TIMEOUT_MS = 30_000

class TailscaleApiServer(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val lock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    private var acceptThread: Thread? = null
    private var clientExecutor: ExecutorService? = null

    fun start() {
        synchronized(lock) {
            if (running) return
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(TailscaleConfig.API_PORT))
            }
            val executor = Executors.newCachedThreadPool()
            running = true
            serverSocket = socket
            clientExecutor = executor
            acceptThread = Thread({ acceptLoop(socket, executor) }, "TailscaleApiServer-Accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Listening on port ${TailscaleConfig.API_PORT}")
        }
    }

    fun stop() {
        val socketToClose: ServerSocket?
        val executorToStop: ExecutorService?
        val threadToJoin: Thread?
        synchronized(lock) {
            if (!running && serverSocket == null) return
            running = false
            socketToClose = serverSocket
            serverSocket = null
            executorToStop = clientExecutor
            clientExecutor = null
            threadToJoin = acceptThread
            acceptThread = null
        }
        try {
            socketToClose?.close()
        } catch (_: IOException) {
        }
        executorToStop?.shutdownNow()
        threadToJoin?.interrupt()
        Log.i(TAG, "Stopped")
    }

    private fun acceptLoop(socket: ServerSocket, executor: ExecutorService) {
        while (running && !socket.isClosed) {
            try {
                val client = socket.accept()
                try {
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    try {
                        client.close()
                    } catch (_: IOException) {
                    }
                }
            } catch (e: SocketException) {
                if (!running || socket.isClosed) break
                Log.w(TAG, "Accept error", e)
            } catch (t: Throwable) {
                if (!running || socket.isClosed) break
                Log.e(TAG, "Unexpected error in accept loop", t)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = CLIENT_SOCKET_TIMEOUT_MS
            val out = socket.getOutputStream()
            val remoteAddr = socket.inetAddress
            if (remoteAddr == null || !TailscaleConfig.isTailscaleOrLoopback(remoteAddr)) {
                writeJsonResponse(out, 403, "Forbidden", """{"error":"forbidden"}""")
                return
            }

            val reader = BufferedReader(
                InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1)
            )
            val requestLine = reader.readLine()
            if (requestLine.isNullOrBlank()) {
                writeJsonResponse(out, 400, "Bad Request", """{"error":"bad_request"}""")
                return
            }

            val parts = requestLine.trim().split(Regex("\\s+"))
            if (parts.size < 2) {
                writeJsonResponse(out, 400, "Bad Request", """{"error":"bad_request"}""")
                return
            }

            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colonIndex = line.indexOf(':')
                if (colonIndex > 0) {
                    val name = line.substring(0, colonIndex).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colonIndex + 1).trim()
                    headers[name] = value
                }
            }

            val authHeader = headers["authorization"]
            val token = if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
                authHeader.substring(7).trim()
            } else {
                null
            }

            if (!TailscaleConfig.isValidToken(appContext, token)) {
                writeJsonResponse(out, 401, "Unauthorized", """{"error":"unauthorized"}""")
                return
            }

            when {
                method == "POST" && path == "/api/0/push-sync" -> {
                    val (ok, message) = MacPushSyncWorker.pushNow(appContext)
                    if (ok) {
                        writeJsonResponse(out, 200, "OK", """{"ok": true}""")
                    } else {
                        val errJson = JSONObject()
                            .put("ok", false)
                            .put("error", message)
                            .toString()
                        writeJsonResponse(out, 502, "Bad Gateway", errJson)
                    }
                }
                method == "GET" && path.startsWith("/api/0/") -> {
                    forwardGet(path, out)
                }
                else -> {
                    writeJsonResponse(out, 404, "Not Found", """{"error":"not_found"}""")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed handling client request", e)
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun forwardGet(path: String, out: OutputStream) {
        val targetUrl = "http://127.0.0.1:${ServerPort.value}$path"
        val apiKey = ensureDashboardApiKey(appContext)
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = UPSTREAM_CONNECT_TIMEOUT_MS
            readTimeout = UPSTREAM_READ_TIMEOUT_MS
            instanceFollowRedirects = false
            if (apiKey.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        }
        try {
            val status = conn.responseCode
            val reason = sanitizeHeaderValue(conn.responseMessage)
                .ifEmpty { defaultReason(status) }
            val contentType = sanitizeHeaderValue(conn.contentType)
                .ifEmpty { "application/json" }
            val bodyBytes = try {
                val stream = if (status in 200..399) {
                    conn.inputStream
                } else {
                    conn.errorStream ?: conn.inputStream
                }
                stream?.use { it.readBytes() } ?: ByteArray(0)
            } catch (_: IOException) {
                ByteArray(0)
            }
            writeRawResponse(out, status, reason, contentType, bodyBytes)
        } catch (e: Exception) {
            val errJson = JSONObject()
                .put("error", e.message ?: "upstream_error")
                .toString()
            writeJsonResponse(out, 502, "Bad Gateway", errJson)
        } finally {
            conn.disconnect()
        }
    }

    private fun writeJsonResponse(out: OutputStream, status: Int, reason: String, jsonBody: String) {
        writeRawResponse(
            out = out,
            status = status,
            reason = reason,
            contentType = "application/json; charset=utf-8",
            body = jsonBody.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun writeRawResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        if (body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    private fun sanitizeHeaderValue(value: String?): String {
        return value?.replace("\r", "")?.replace("\n", "")?.trim().orEmpty()
    }

    private fun defaultReason(status: Int): String {
        return when (status) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            else -> "OK"
        }
    }
}

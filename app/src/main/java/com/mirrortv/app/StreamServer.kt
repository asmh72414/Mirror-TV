
package com.mirrortv.app

import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class StreamServer(
    private val port: Int = 8080
) : Closeable {

    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeClient: Socket? = null

    @Volatile
    private var clientOutput: java.io.OutputStream? = null

    private val lock = Any()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        Thread({
            try {
                val server = ServerSocket(port)
                serverSocket = server

                while (running.get()) {
                    val socket = server.accept()
                    Thread({
                        handleClient(socket)
                    }, "MirrorTV-HTTP-Client").start()
                }
            } catch (_: Exception) {
                if (running.get()) close()
            }
        }, "MirrorTV-HTTP-Server").start()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10000

            val input = socket.getInputStream()
            val request = StringBuilder()
            val buffer = ByteArray(1)

            while (request.length < 8192) {
                val count = input.read(buffer)
                if (count <= 0) return

                request.append(buffer[0].toInt().toChar())

                if (request.endsWith("\r\n\r\n")) break
            }

            val requestLine = request.toString()
                .lineSequence()
                .firstOrNull() ?: return

            if (!requestLine.startsWith("GET /live.ts")) {
                val error =
                    "HTTP/1.1 404 Not Found\r\n" +
                    "Connection: close\r\n" +
                    "Content-Length: 0\r\n\r\n"

                socket.getOutputStream().write(
                    error.toByteArray(StandardCharsets.US_ASCII)
                )
                return
            }

            socket.soTimeout = 0

            val output = socket.getOutputStream()

            val response =
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Connection: keep-alive\r\n\r\n"

            output.write(response.toByteArray(StandardCharsets.US_ASCII))
            output.flush()

            synchronized(lock) {
                activeClient?.close()
                activeClient = socket
                clientOutput = output
            }

            while (running.get() && !socket.isClosed) {
                Thread.sleep(500)
            }

        } catch (_: Exception) {
        } finally {
            synchronized(lock) {
                if (activeClient === socket) {
                    activeClient = null
                    clientOutput = null
                }
            }

            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    fun send(data: ByteArray) {
        if (!running.get() || data.isEmpty()) return

        synchronized(lock) {
            try {
                clientOutput?.write(data)
                clientOutput?.flush()
            } catch (_: Exception) {
                try {
                    activeClient?.close()
                } catch (_: Exception) {
                }

                activeClient = null
                clientOutput = null
            }
        }
    }

    override fun close() {
        running.set(false)

        synchronized(lock) {
            try {
                activeClient?.close()
            } catch (_: Exception) {
            }

            activeClient = null
            clientOutput = null
        }

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }

        serverSocket = null
    }
}

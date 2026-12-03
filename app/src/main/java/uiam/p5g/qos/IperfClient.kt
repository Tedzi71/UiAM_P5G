package uiam.p5g.qos

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class IperfClient {

    data class IperfProgress(
        val elapsedSec: Int,
        val totalSec: Int,
        val currentMbps: Double,
        val totalBytes: Long,
        val status: String
    )

    data class IperfResult(
        val isSuccess: Boolean,
        val dlThroughputMbps: Double,
        val ulThroughputMbps: Double,
        val totalBytesTransferred: Long,
        val durationSec: Int,
        val statusMessage: String
    )

    suspend fun runTest(
        serverIp: String,
        serverPort: Int = 5201,
        isDownload: Boolean = true,
        durationSec: Int = 10,
        onProgress: ((IperfProgress) -> Unit)? = null
    ): IperfResult = withContext(Dispatchers.IO) {
        if (serverIp.isBlank()) {
            return@withContext IperfResult(
                isSuccess = false,
                dlThroughputMbps = 0.0,
                ulThroughputMbps = 0.0,
                totalBytesTransferred = 0L,
                durationSec = durationSec,
                statusMessage = "Server IP not configured"
            )
        }

        val safeDuration = durationSec.coerceIn(1, 300)
        var controlSocket: Socket? = null
        var dataSocket: Socket? = null
        var transferJob: Job? = null
        var timerJob: Job? = null
        val totalBytes = AtomicLong(0L)
        var testStartMs = 0L
        var testEndMs = 0L

        try {
            controlSocket = Socket().apply {
                connect(InetSocketAddress(serverIp, serverPort), 3000)
                tcpNoDelay = true
                keepAlive = true
                soTimeout = (safeDuration + 10) * 1000
            }

            val controlIn = DataInputStream(controlSocket.getInputStream())
            val controlOut = DataOutputStream(controlSocket.getOutputStream())

            // iperf3 cookie handshake: exactly 37 bytes (36-char ASCII UUID + null terminator)
            val cookieBytes = (UUID.randomUUID().toString() + "\u0000").toByteArray(Charsets.US_ASCII)
            controlOut.write(cookieBytes)
            controlOut.flush()

            val transferRunning = AtomicBoolean(false)
            var serverErrorMsg: String? = null

            withTimeoutOrNull((safeDuration + 8) * 1000L) {
                coroutineScope {
                    loop@ while (isActive && !controlSocket.isClosed) {
                        val rawState = controlIn.read()
                        if (rawState == -1) break@loop

                        when (rawState) {
                            STATE_PARAM_EXCHANGE -> {
                                val paramsJson = """{"tcp":true,"omit":0,"time":$safeDuration,"num":0,"blockcount":0,"parallel":1,"len":65536,"mss":1300,"reverse":$isDownload,"client_version":"3.16"}"""
                                val jsonBytes = paramsJson.toByteArray(Charsets.UTF_8)
                                controlOut.writeInt(jsonBytes.size)
                                controlOut.write(jsonBytes)
                                controlOut.flush()
                            }

                            STATE_CREATE_STREAMS -> {
                                dataSocket = Socket().apply {
                                    sendBufferSize = 128 * 1024
                                    receiveBufferSize = 128 * 1024
                                    connect(InetSocketAddress(serverIp, serverPort), 3000)
                                    tcpNoDelay = true
                                    soTimeout = (safeDuration + 5) * 1000
                                }
                                val dataOut = dataSocket!!.getOutputStream()
                                dataOut.write(cookieBytes)
                                dataOut.flush()
                            }

                            STATE_TEST_START -> {
                                // Server is preparing to start the test
                            }

                            STATE_TEST_RUNNING -> {
                                val activeDataSocket = dataSocket ?: break@loop
                                transferRunning.set(true)
                                testStartMs = System.currentTimeMillis()
                                val targetEndMs = testStartMs + safeDuration * 1000L

                                // In iperf3, the client always drives the test timer and sends TEST_END
                                timerJob = launch(Dispatchers.IO) {
                                    delay(safeDuration * 1000L)
                                    transferRunning.set(false)
                                    if (testEndMs == 0L) testEndMs = System.currentTimeMillis()
                                    if (!isDownload) {
                                        try { activeDataSocket.shutdownOutput() } catch (_: Exception) {}
                                    }
                                    if (!controlSocket.isClosed) {
                                        try {
                                            controlSocket.soTimeout = 3000
                                            synchronized(controlOut) {
                                                controlOut.writeByte(STATE_TEST_END)
                                                controlOut.flush()
                                            }
                                        } catch (_: Exception) {}
                                    }
                                }

                                transferJob = launch(Dispatchers.IO) {
                                    val buffer = ByteArray(64 * 1024)
                                    var lastIntervalTime = testStartMs
                                    var lastIntervalBytes = 0L

                                    try {
                                        if (isDownload) {
                                            val dataIn = activeDataSocket.getInputStream()
                                            while (isActive && transferRunning.get() && !activeDataSocket.isClosed) {
                                                val read = dataIn.read(buffer)
                                                if (read == -1) break
                                                val currentTotal = totalBytes.addAndGet(read.toLong())

                                                val now = System.currentTimeMillis()
                                                val intervalMs = now - lastIntervalTime
                                                if (intervalMs >= 1000L) {
                                                    val intervalBytes = currentTotal - lastIntervalBytes
                                                    val mbps = (intervalBytes * 8.0) / (intervalMs / 1000.0) / 1_000_000.0
                                                    val elapsedSec = ((now - testStartMs) / 1000L).toInt().coerceAtMost(safeDuration)
                                                    onProgress?.invoke(
                                                        IperfProgress(
                                                            elapsedSec = elapsedSec,
                                                            totalSec = safeDuration,
                                                            currentMbps = (mbps * 100).toInt() / 100.0,
                                                            totalBytes = currentTotal,
                                                            status = "RUNNING"
                                                        )
                                                    )
                                                    lastIntervalTime = now
                                                    lastIntervalBytes = currentTotal
                                                }
                                            }
                                        } else {
                                            val dataOut = activeDataSocket.getOutputStream()
                                            while (isActive && transferRunning.get() && System.currentTimeMillis() < targetEndMs && !activeDataSocket.isClosed) {
                                                dataOut.write(buffer)
                                                val currentTotal = totalBytes.addAndGet(buffer.size.toLong())

                                                val now = System.currentTimeMillis()
                                                val intervalMs = now - lastIntervalTime
                                                if (intervalMs >= 1000L) {
                                                    val intervalBytes = currentTotal - lastIntervalBytes
                                                    val mbps = (intervalBytes * 8.0) / (intervalMs / 1000.0) / 1_000_000.0
                                                    val elapsedSec = ((now - testStartMs) / 1000L).toInt().coerceAtMost(safeDuration)
                                                    onProgress?.invoke(
                                                        IperfProgress(
                                                            elapsedSec = elapsedSec,
                                                            totalSec = safeDuration,
                                                            currentMbps = (mbps * 100).toInt() / 100.0,
                                                            totalBytes = currentTotal,
                                                            status = "RUNNING"
                                                        )
                                                    )
                                                    lastIntervalTime = now
                                                    lastIntervalBytes = currentTotal
                                                }
                                            }
                                        }
                                    } catch (_: Exception) {
                                        // Socket closed on TEST_END or cancellation
                                    } finally {
                                        if (testEndMs == 0L) testEndMs = System.currentTimeMillis()
                                    }
                                }
                            }

                            STATE_TEST_END -> {
                                transferRunning.set(false)
                                if (testEndMs == 0L) testEndMs = System.currentTimeMillis()
                                try { dataSocket?.close() } catch (_: Exception) {}
                                transferJob?.join()
                            }

                            STATE_EXCHANGE_RESULTS -> {
                                transferRunning.set(false)
                                if (testEndMs == 0L) testEndMs = System.currentTimeMillis()
                                try { dataSocket?.close() } catch (_: Exception) {}

                                val serverLen = controlIn.readInt()
                                if (serverLen in 1..1_000_000) {
                                    val serverBytes = ByteArray(serverLen)
                                    controlIn.readFully(serverBytes)
                                }
                                val bytesTransferred = totalBytes.get()
                                val actualSec = if (testStartMs > 0L && testEndMs > testStartMs) {
                                    (testEndMs - testStartMs) / 1000.0
                                } else {
                                    safeDuration.toDouble()
                                }
                                val clientResults = """{"cpu_util_total":0.0,"cpu_util_user":0.0,"cpu_util_system":0.0,"sender_has_retransmits":0,"streams":[{"id":1,"bytes":$bytesTransferred,"retransmits":0,"jitter":0.0,"errors":0,"packets":0,"start_time":0.0,"end_time":$actualSec}]}"""
                                val resBytes = clientResults.toByteArray(Charsets.UTF_8)
                                synchronized(controlOut) {
                                    controlOut.writeInt(resBytes.size)
                                    controlOut.write(resBytes)
                                    controlOut.flush()
                                }
                            }

                            STATE_DISPLAY_RESULTS -> {
                                synchronized(controlOut) {
                                    controlOut.writeByte(STATE_IPERF_DONE)
                                    controlOut.flush()
                                }
                            }

                            STATE_IPERF_DONE -> {
                                break@loop
                            }

                            STATE_ACCESS_DENIED -> {
                                serverErrorMsg = "Server busy (another iperf3 test is in progress)"
                                break@loop
                            }

                            STATE_SERVER_ERROR -> {
                                serverErrorMsg = "iperf3 server error"
                                break@loop
                            }
                        }
                    }
                }
            }

            timerJob?.cancel()
            transferRunning.set(false)
            try { dataSocket?.close() } catch (_: Exception) {}
            transferJob?.join()

            if (serverErrorMsg != null) {
                onProgress?.invoke(
                    IperfProgress(0, safeDuration, 0.0, 0L, "ERROR")
                )
                return@withContext IperfResult(
                    isSuccess = false,
                    dlThroughputMbps = 0.0,
                    ulThroughputMbps = 0.0,
                    totalBytesTransferred = 0L,
                    durationSec = safeDuration,
                    statusMessage = serverErrorMsg
                )
            }

            val finalBytes = totalBytes.get()
            val endMs = if (testEndMs > testStartMs) testEndMs else System.currentTimeMillis()
            val totalDurationSec = if (testStartMs > 0L && endMs > testStartMs) {
                (endMs - testStartMs) / 1000.0
            } else {
                safeDuration.toDouble()
            }

            val avgMbps = if (totalDurationSec > 0) {
                (finalBytes * 8.0) / totalDurationSec / 1_000_000.0
            } else 0.0
            val formattedMbps = (avgMbps * 100).toInt() / 100.0

            onProgress?.invoke(
                IperfProgress(
                    elapsedSec = safeDuration,
                    totalSec = safeDuration,
                    currentMbps = formattedMbps,
                    totalBytes = finalBytes,
                    status = "COMPLETED"
                )
            )

            if (isDownload) {
                IperfResult(
                    isSuccess = finalBytes > 0L,
                    dlThroughputMbps = formattedMbps,
                    ulThroughputMbps = 0.0,
                    totalBytesTransferred = finalBytes,
                    durationSec = safeDuration,
                    statusMessage = if (finalBytes > 0L) "Success: $formattedMbps Mbps" else "No data received from server"
                )
            } else {
                IperfResult(
                    isSuccess = finalBytes > 0L,
                    dlThroughputMbps = 0.0,
                    ulThroughputMbps = formattedMbps,
                    totalBytesTransferred = finalBytes,
                    durationSec = safeDuration,
                    statusMessage = if (finalBytes > 0L) "Success: $formattedMbps Mbps" else "No data sent to server"
                )
            }
        } catch (e: Exception) {
            val measuredBytes = totalBytes.get()
            if (testStartMs > 0L && measuredBytes > 0L) {
                val endMs = if (testEndMs > testStartMs) testEndMs else System.currentTimeMillis()
                val elapsedSec = ((endMs - testStartMs) / 1000.0).coerceAtLeast(0.1)
                val formattedMbps = (((measuredBytes * 8.0) / elapsedSec / 1_000_000.0) * 100).toInt() / 100.0
                onProgress?.invoke(
                    IperfProgress(safeDuration, safeDuration, formattedMbps, measuredBytes, "COMPLETED")
                )
                return@withContext IperfResult(
                    isSuccess = true,
                    dlThroughputMbps = if (isDownload) formattedMbps else 0.0,
                    ulThroughputMbps = if (isDownload) 0.0 else formattedMbps,
                    totalBytesTransferred = measuredBytes,
                    durationSec = safeDuration,
                    statusMessage = "Success: $formattedMbps Mbps (partial summary timeout)"
                )
            }

            val errorMsg = when (e) {
                is java.net.ConnectException -> "Server at $serverIp:$serverPort unreachable (Connection Refused)"
                is java.net.SocketTimeoutException -> "Connection to $serverIp:$serverPort timed out"
                is java.net.UnknownHostException -> "Host $serverIp unresolved"
                else -> "iperf3 error: ${e.message}"
            }

            onProgress?.invoke(
                IperfProgress(
                    elapsedSec = 0,
                    totalSec = safeDuration,
                    currentMbps = 0.0,
                    totalBytes = 0L,
                    status = "UNREACHABLE"
                )
            )

            IperfResult(
                isSuccess = false,
                dlThroughputMbps = 0.0,
                ulThroughputMbps = 0.0,
                totalBytesTransferred = 0L,
                durationSec = safeDuration,
                statusMessage = errorMsg
            )
        } finally {
            timerJob?.cancel()
            transferJob?.cancel()
            try { dataSocket?.close() } catch (_: Exception) {}
            try { controlSocket?.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val STATE_TEST_START = 1
        private const val STATE_TEST_RUNNING = 2
        private const val STATE_TEST_END = 4
        private const val STATE_PARAM_EXCHANGE = 9
        private const val STATE_CREATE_STREAMS = 10
        private const val STATE_EXCHANGE_RESULTS = 13
        private const val STATE_DISPLAY_RESULTS = 14
        private const val STATE_IPERF_DONE = 16
        private const val STATE_ACCESS_DENIED = 255 // -1 signed byte
        private const val STATE_SERVER_ERROR = 254  // -2 signed byte
    }
}

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.lswlc33.zeehocoui.platform

import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import platform.Foundation.*
import platform.posix.*

internal data class IosMeterEndpoint(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val transport: String,
)

internal data class IosMeterTcpReply(
    val ok: Boolean,
    val text: String = "",
    val error: String = "",
)

/**
 * iOS local-network P2P / Wi-Fi Direct equivalent client for Zeeho instruments.
 * Because iOS does not expose Android's WifiP2pManager API, this client connects over the
 * vehicle's local Wi-Fi hotspot / LAN (default 192.168.0.1 / 192.168.49.1) using non-blocking
 * POSIX TCP sockets compatible with MeterOtaWire (TCP 10950) and instrument control endpoints.
 */
internal object IosMeterNetworkClient {
    const val DEFAULT_OTA_PORT = 10950
    const val DEFAULT_PXC_PORT = 10930
    private val CANDIDATE_HOSTS = listOf("192.168.0.1", "192.168.49.1", "192.168.1.1")

    /** 与 Android MeterPackPusher 对齐的离线整包线协议常量（TCP 10086）。 */
    private const val HEADER_GAP_MS = 1000L
    private const val DRAIN_MIN_MS = 3000L
    private const val DRAIN_QUIET_MS = 2000L
    private const val DRAIN_MAX_MS = 25000L
    private const val DRAIN_POLL_MS = 50
    private const val OBSERVE_WAIT_MS = 2000L
    private const val PORT_WAIT_MS = 30000L
    private const val PORT_RETRY_MS = 500L
    private const val PORT_CONNECT_TIMEOUT_MS = 8000
    private const val PACK_CHUNK = 256L * 1024
    internal const val METER_PACK_REMOTE_NAME = "GEMINI_PACK.BIN"

    internal fun openConnectedSocketInternal(host: String, port: Int, timeoutMs: Int): Int? =
        openConnectedSocket(host, port, timeoutMs)

    /** TCP connect-only diagnostics. No application payload is ever sent. */
    internal suspend fun diagnosePorts(onResult: (String) -> Unit) = withContext(Dispatchers.IO) {
        val hosts = listOf("192.168.0.1", "192.168.49.1", "192.168.1.1")
        val ports = listOf(10086, 10950)
        onResult("[OTA诊断] 开始 TCP connect-only 探测；不会发送任何数据。")
        for (host in hosts) {
            for (port in ports) {
                ensureActive()
                val result = openConnectedSocketDetailed(host, port, 1800)
                result.fd?.let { close(it) }
                val status = if (result.fd != null) "OPEN" else "FAILED"
                onResult("[OTA诊断] host=$host port=$port result=$status stage=${result.stage} errno=${result.errorCode} elapsedMs=${result.elapsedMs}")
            }
        }
        onResult("[OTA诊断] 探测结束。10950 可连接仅代表 TCP 服务可达，不代表支持 GEMINI 离线整包协议。")
    }

    internal fun writeAllInternal(fd: Int, bytes: ByteArray, timeoutMs: Int): Boolean =
        writeAll(fd, bytes, timeoutMs)

    internal fun closeInternal(fd: Int) { close(fd) }

    internal fun readExactInternal(fd: Int, count: Int, timeoutMs: Int): ByteArray? {
        if (count <= 0) return ByteArray(0)
        val out = ByteArray(count)
        var offset = 0
        val deadline = NSDate().timeIntervalSince1970 * 1000.0 + timeoutMs.coerceAtLeast(100)
        while (offset < count) {
            val remainingMs = (deadline - NSDate().timeIntervalSince1970 * 1000.0).toInt()
            if (remainingMs <= 0) return null
            val chunk = readAvailable(fd, remainingMs, count - offset)
            if (chunk.isEmpty()) return null
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    internal fun readHttpBodyInternal(fd: Int, timeoutMs: Int, max: Int): String? {
        val buffer = StringBuilder()
        val deadline = NSDate().timeIntervalSince1970 * 1000.0 + timeoutMs.coerceAtLeast(200)
        while (NSDate().timeIntervalSince1970 * 1000.0 < deadline && buffer.length <= max + 1024) {
            val chunk = readAvailable(fd, 80, maxBytes = 512)
            if (chunk.isEmpty()) break
            buffer.append(chunk.decodeToString())
        }
        val text = buffer.toString()
        val marker = "\r\n\r\n"
        val end = text.indexOf(marker)
        if (end < 0 || !text.startsWith("HTTP/1.1 200 OK")) return null
        return text.substring(end + marker.length).take(max)
    }

    suspend fun discoverMeters(onLog: (String) -> Unit = {}): List<IosMeterEndpoint> = withContext(Dispatchers.IO) {
        val found = mutableListOf<IosMeterEndpoint>()
        for (host in CANDIDATE_HOSTS) {
            val otaProbe = probeTcpPortDetailed(host, DEFAULT_OTA_PORT, timeoutMs = 700)
            onLog("scan probe host=$host port=$DEFAULT_OTA_PORT reachable=${otaProbe.fd != null} stage=${otaProbe.stage} errno=${otaProbe.errorCode} elapsedMs=${otaProbe.elapsedMs}")
            if (otaProbe.fd != null) {
                close(otaProbe.fd)
                found.add(
                    IosMeterEndpoint(
                        id = "$host:$DEFAULT_OTA_PORT",
                        name = "Zeeho Meter ($host)",
                        host = host,
                        port = DEFAULT_OTA_PORT,
                        transport = "wifi_lan",
                    )
                )
            } else {
                val pxcProbe = probeTcpPortDetailed(host, DEFAULT_PXC_PORT, timeoutMs = 500)
                onLog("scan probe host=$host port=$DEFAULT_PXC_PORT reachable=${pxcProbe.fd != null} stage=${pxcProbe.stage} errno=${pxcProbe.errorCode} elapsedMs=${pxcProbe.elapsedMs}")
                if (pxcProbe.fd != null) {
                    close(pxcProbe.fd)
                    found.add(
                    IosMeterEndpoint(
                        id = "$host:$DEFAULT_PXC_PORT",
                        name = "Zeeho Instrument ($host)",
                        host = host,
                        port = DEFAULT_PXC_PORT,
                        transport = "wifi_lan",
                    )
                    )
                }
            }
        }
        onLog("scan summary candidates=${CANDIDATE_HOSTS.joinToString(",")} found=${found.joinToString(";") { "${it.host}:${it.port}" }}")
        found
    }

    suspend fun exchangeText(
        host: String,
        port: Int = DEFAULT_OTA_PORT,
        command: String,
        timeoutMs: Int = 3_000,
    ): IosMeterTcpReply = withContext(Dispatchers.IO) {
        val fd = openConnectedSocket(host, port, timeoutMs)
            ?: return@withContext IosMeterTcpReply(ok = false, error = "CONNECT_FAILED")
        try {
            val payload = (if (command.endsWith("\n")) command else "$command\n").encodeToByteArray()
            if (!writeAll(fd, payload, timeoutMs)) {
                return@withContext IosMeterTcpReply(ok = false, error = "WRITE_FAILED")
            }
            val reply = readAvailable(fd, timeoutMs, maxBytes = 8192)
            IosMeterTcpReply(ok = true, text = reply.decodeToString().trim())
        } finally {
            close(fd)
        }
    }

    suspend fun sendBinary(
        host: String,
        port: Int = DEFAULT_OTA_PORT,
        headerLine: String?,
        data: ByteArray,
        timeoutMs: Int = 15_000,
        onProgress: (Int) -> Unit = {},
    ): IosMeterTcpReply = sendBinaryChunks(host, port, headerLine, data.size.toLong(), timeoutMs, onProgress) { offset, count ->
        data.copyOfRange(offset.toInt(), offset.toInt() + count)
    }

    internal enum class IosMeterPackResult { FAILED, PACK_SENT, FLASH_NO_REPLY, FLASH_DISCONNECTED, FLASH_REPLY }

    internal class IosMeterPackOutcome(val result: IosMeterPackResult, val stage: String, val received: Long = 0L)

    /**
     * 离线整包推送（对应 Android MeterPackPusher / 参考实现 _KeyOtaSocketSession）：
     * 大小帧 → 1s → GEMINI_PACK.BIN → 1s → 包体 → 排空落盘 → 「OTA」触发。
     * 与旧实现不同：不再发送 "START OTA <size>" 文本行（仪表会把其当作大小帧解析失败并断开连接）。
     * iOS 不补发触发指令，与文档「手机 OTA 与 iOS 维持原协议」一致。
     */
    private suspend fun pushMeterPack(
        host: String, port: Int, total: Long, triggerFlash: Boolean,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onPhase: (String) -> Unit = { },
        onLog: (String) -> Unit = { },
        read: (Int) -> ByteArray?,
    ): IosMeterPackOutcome = withContext(Dispatchers.IO) {
        if (port !in 1..65535 || total <= 0L) return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "verify")
        onPhase("port_wait")
        val connectDeadlineMs = nowMs() + PORT_WAIT_MS
        var connected: Int? = null
        var connectAttempts = 0
        var lastConnect: IosMeterSocketConnectResult? = null
        onLog("tcp connect begin; host=$host; port=$port; timeoutMs=$PORT_CONNECT_TIMEOUT_MS; overallWaitMs=$PORT_WAIT_MS")
        while (connected == null) {
            ensureActive()
            connectAttempts++
            val attempt = openConnectedSocketDetailed(host, port, PORT_CONNECT_TIMEOUT_MS)
            lastConnect = attempt
            connected = attempt.fd
            if (connected == null) {
                if (connectAttempts == 1 || connectAttempts % 5 == 0 || nowMs() >= connectDeadlineMs) {
                    onLog("tcp connect attempt=$connectAttempts; stage=${attempt.stage}; errno=${attempt.errorCode}; elapsedMs=${attempt.elapsedMs}")
                }
                if (nowMs() >= connectDeadlineMs) {
                    onLog("tcp connect failed; attempts=$connectAttempts; lastStage=${attempt.stage}; errno=${attempt.errorCode}")
                    return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "connect")
                }
                delay(PORT_RETRY_MS)
            }
        }
        val socket = checkNotNull(connected)
        onLog("tcp connected; host=$host; port=$port; attempts=$connectAttempts; connectElapsedMs=${lastConnect?.elapsedMs ?: 0}")
        try {
            onPhase("connect")
            var received = 0L

            // 大小帧：恰好 3 位时补换行（旧固件兼容）。
            val sizeText = total.toString()
            val sizeFrame = (if (sizeText.length == 3) "$sizeText\n" else sizeText).encodeToByteArray()
            val sizeWrite = writeAllDetailed(socket, sizeFrame, 3_000)
            if (!sizeWrite.success) {
                onLog("size write failed; frameBytes=${sizeFrame.size}; sent=${sizeWrite.sent}; errno=${sizeWrite.errorCode}; reason=${sizeWrite.reason}")
                return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "size", received)
            }
            onLog("size sent; bytes=$total; frameBytes=${sizeFrame.size}; waitMs=$HEADER_GAP_MS")
            delay(HEADER_GAP_MS)

            val filenameFrame = METER_PACK_REMOTE_NAME.encodeToByteArray()
            val filenameWrite = writeAllDetailed(socket, filenameFrame, 3_000)
            if (!filenameWrite.success) {
                onLog("filename write failed; frameBytes=${filenameFrame.size}; sent=${filenameWrite.sent}; errno=${filenameWrite.errorCode}; reason=${filenameWrite.reason}")
                return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "filename", received)
            }
            onLog("filename sent; name=$METER_PACK_REMOTE_NAME; frameBytes=${filenameFrame.size}; waitMs=$HEADER_GAP_MS")
            delay(HEADER_GAP_MS)

            onPhase("data")
            var offset = 0L
            var percent = -1
            while (offset < total) {
                ensureActive()
                val count = minOf(PACK_CHUNK, total - offset).toInt()
                val chunk = read(count) ?: run {
                    onLog("file read failed; chunkOffset=$offset; requestedBytes=$count; reason=unexpected_eof_or_read_error")
                    return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "data", received)
                }
                val writeResult = writeAllDetailed(socket, chunk, 30_000)
                if (!writeResult.success) {
                    onLog(
                        "data write failed; chunkOffset=$offset; chunkBytes=$count; " +
                            "chunkSent=${writeResult.sent}; errno=${writeResult.errorCode}; reason=${writeResult.reason}"
                    )
                    return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "data", received)
                }
                offset += count
                // 非阻塞排读：跟进仪表 ACK 并尽早发现断线（对齐 Android Receiver）。
                while (true) {
                    val n = probeReceive(socket, 0)
                    if (n == -1) break
                    if (n == -2) return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "data", received)
                    received += n.toLong()
                }
                val next = (offset * 100 / total).toInt()
                if (next != percent) {
                    percent = next
                    if (offset < total || !triggerFlash) onProgress(offset, total)
                }
            }
            onLog("body done; sent=$offset; expected=$total")

            // 排空落盘：至少 3 秒，且连续 2 秒无回包；超过 25 秒仍有回包则不发送 OTA。
            onPhase("drain")
            val drainStartMs = nowMs()
            var lastReceiveMs = 0L
            val drainBase = received
            while (true) {
                ensureActive()
                val n = probeReceive(socket, DRAIN_POLL_MS)
                if (n == -2) {
                    onLog("drain abort; reason=disconnected; received=" + (received - drainBase))
                    return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "drain", received)
                }
                if (n > 0) {
                    received += n.toLong()
                    lastReceiveMs = nowMs()
                }
                val elapsedMs = nowMs() - drainStartMs
                val quietMs = if (lastReceiveMs == 0L) elapsedMs else nowMs() - lastReceiveMs
                if (elapsedMs >= DRAIN_MAX_MS) {
                    onLog("drain abort; reason=quiet_timeout; waitedMs=$elapsedMs; received=" + (received - drainBase))
                    return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "drain", received)
                }
                if (elapsedMs >= DRAIN_MIN_MS && quietMs >= DRAIN_QUIET_MS) {
                    onLog("drain complete; received=" + (received - drainBase) + "; waitedMs=$elapsedMs")
                    break
                }
            }

            if (!triggerFlash) {
                onLog("done (no flash trigger)")
                return@withContext IosMeterPackOutcome(IosMeterPackResult.PACK_SENT, "wait", received)
            }
            onPhase("trigger")
            onLog("trigger write begin; connection=upload")
            val triggerFrame = "OTA".encodeToByteArray()
            val triggerWrite = writeAllDetailed(socket, triggerFrame, 5_000)
            if (!triggerWrite.success) {
                onLog("trigger write failed; frameBytes=${triggerFrame.size}; sent=${triggerWrite.sent}; errno=${triggerWrite.errorCode}; reason=${triggerWrite.reason}")
                return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "trigger", received)
            }
            onLog("trigger sent; command=OTA; bytes=${triggerWrite.sent}")
            onPhase("wait")
            onProgress(total, total)
            val observeStartMs = nowMs()
            val observeBase = received
            var broken = false
            while (nowMs() - observeStartMs < OBSERVE_WAIT_MS) {
                ensureActive()
                val n = probeReceive(socket, 200)
                if (n == -2) {
                    broken = true
                    break
                }
                if (n > 0) received += n.toLong()
            }
            val after = received - observeBase
            val result = when {
                after > 0L -> IosMeterPackResult.FLASH_REPLY
                broken -> IosMeterPackResult.FLASH_DISCONNECTED
                else -> IosMeterPackResult.FLASH_NO_REPLY
            }
            onLog(if (after > 0L) "flash reply; received=$after" else if (broken) "closed by meter" else "observation ended; received=0")
            IosMeterPackOutcome(result, "wait", received)
        } finally {
            closeInternal(socket)
        }
    }

    /** 从已验证的固件文件流式推送，不把整包读进内存。 */
    internal suspend fun pushMeterPackFile(
        host: String, port: Int, file: FirmwareFile, triggerFlash: Boolean,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onPhase: (String) -> Unit = { },
        onLog: (String) -> Unit = { },
    ): IosMeterPackOutcome = withContext(Dispatchers.IO) {
        val stream = fopen(file.path, "rb")
            ?: return@withContext IosMeterPackOutcome(IosMeterPackResult.FAILED, "open")
        try {
            pushMeterPack(host, port, file.bytes, triggerFlash, onProgress, onPhase, onLog) { count ->
                val bytes = ByteArray(count)
                val read = bytes.usePinned { pinned -> fread(pinned.addressOf(0), 1uL, count.convert(), stream) }
                if (read == count.toULong()) bytes else null
            }
        } finally {
            fclose(stream)
        }
    }

    /** 推送内存中的整包字节（本地导入的包）。 */
    internal suspend fun pushMeterPackBytes(
        host: String, port: Int, data: ByteArray, triggerFlash: Boolean,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onPhase: (String) -> Unit = { },
        onLog: (String) -> Unit = { },
    ): IosMeterPackOutcome = withContext(Dispatchers.IO) {
        var offset = 0
        pushMeterPack(host, port, data.size.toLong(), triggerFlash, onProgress, onPhase, onLog) { count ->
            if (offset + count > data.size) null else data.copyOfRange(offset, offset + count).also { offset += count }
        }
    }

    /** 限时探测仪表回包：-1 无数据（超时），-2 对端关闭或读错误，>0 读到的字节数（内容丢弃，仅计数）。 */
    private fun probeReceive(fd: Int, timeoutMs: Int): Int = memScoped {
        val pfd = alloc<pollfd>()
        pfd.fd = fd
        pfd.events = POLLIN.convert()
        if (poll(pfd.ptr, 1u, timeoutMs) <= 0) return -1
        val buf = ByteArray(8192)
        val n = buf.usePinned { pinned -> recv(fd, pinned.addressOf(0), 8192.convert(), 0) }
        if (n <= 0L) -2 else n.toInt()
    }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

    private suspend fun sendBinaryChunks(
        host: String, port: Int, headerLine: String?, total: Long, timeoutMs: Int,
        onProgress: (Int) -> Unit, read: (Long, Int) -> ByteArray?,
    ): IosMeterTcpReply = withContext(Dispatchers.IO) {
        val fd = openConnectedSocket(host, port, timeoutMs.coerceAtMost(5_000))
            ?: return@withContext IosMeterTcpReply(false, error = "CONNECT_FAILED")
        try {
            ensureActive()
            if (!headerLine.isNullOrBlank()) {
                val header = (if (headerLine.endsWith("\n")) headerLine else "$headerLine\n").encodeToByteArray()
                if (!writeAll(fd, header, 3_000)) return@withContext IosMeterTcpReply(false, error = "HEADER_WRITE_FAILED")
            }
            var offset = 0L
            var percent = -1
            while (offset < total) {
                ensureActive()
                val count = minOf(8192L, total - offset).toInt()
                val chunk = read(offset, count) ?: return@withContext IosMeterTcpReply(false, error = "FILE_READ_FAILED")
                if (!writeAll(fd, chunk, timeoutMs)) return@withContext IosMeterTcpReply(false, error = "DATA_WRITE_FAILED")
                offset += count
                val next = (offset * 100 / total).toInt()
                if (next != percent) { percent = next; onProgress(next) }
            }
            val reply = readAvailable(fd, 3_000, maxBytes = 4096)
            IosMeterTcpReply(ok = true, text = reply.decodeToString().trim())
        } finally {
            close(fd)
        }
    }

    suspend fun probeCastStatus(host: String, displayMode: String, timeoutMs: Int = 2_000): Boolean = withContext(Dispatchers.IO) {
        val fd = openConnectedSocket(host, DEFAULT_PXC_PORT, timeoutMs) ?: return@withContext false
        try {
            val requestedMode = if (displayMode == "fullscreen") "fullscreen" else "original"
            val body = ("{\"phoneType\":\"Android\",\"packageName\":\"io.github.lswlc33.zeehocoui\",\"displayMode\":\"" +
                requestedMode + "\"}").encodeToByteArray()
            val length = 16 + body.size
            val frame = ByteArray(length)
            putI32Le(frame, 0, 0x70000010)
            putI32Le(frame, 4, length)
            putI32Le(frame, 8, length xor 0x70000010)
            putI32Le(frame, 12, 0)
            body.copyInto(frame, 16)
            if (!writeAll(fd, frame, timeoutMs)) return@withContext false
            var received = readAvailable(fd, timeoutMs, maxBytes = 4096)
            if (received.size < 16) return@withContext false
            val declared = readI32Le(received, 4)
            while (received.size < declared && received.size < 65536) {
                val more = readAvailable(fd, timeoutMs, maxBytes = 4096)
                if (more.isEmpty()) break
                received += more
            }
            if (readI32Le(received, 0) != 0x70000011) return@withContext false
            val end = declared.coerceIn(16, received.size)
            val reply = received.copyOfRange(16, end).decodeToString()
            if (!Regex("\"status\"\\s*:\\s*true").containsMatchIn(reply)) return@withContext false
            val receiptMode = Regex("\"displayMode\"\\s*:\\s*\"([^\"]*)\"").find(reply)?.groupValues?.get(1)
            requestedMode == "fullscreen" && receiptMode == "fullscreen" ||
                requestedMode == "original" && (receiptMode == null || receiptMode == "original")
        } finally {
            close(fd)
        }
    }

    private fun putI32Le(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readI32Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun probeTcpPortDetailed(host: String, port: Int, timeoutMs: Int): IosMeterSocketConnectResult =
        openConnectedSocketDetailed(host, port, timeoutMs)

    fun openMeterApps(host: String, phone: String, delegate: IosMeterAppsDelegate, validate: () -> Unit): MeterAppConnection {
        val fd = checkNotNull(openConnectedSocket(host, HKTP_PORT, 3_000, phone))
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        return object : MeterAppConnection {
            override fun readExactly(count: Int): ByteArray {
                val result = ByteArray(count)
                var offset = 0
                while (offset < count) {
                    validate()
                    check(started.elapsedNow().inWholeSeconds < 45)
                    val chunk = readAvailable(fd, 10_000, count - offset)
                    check(chunk.isNotEmpty())
                    chunk.copyInto(result, offset)
                    offset += chunk.size
                }
                return result
            }
            override fun write(frame: ByteArray) {
                validate()
                check(started.elapsedNow().inWholeSeconds < 45 && writeAll(fd, frame, 10_000))
            }
            override fun sign(seed: ByteArray, challenge: ByteArray): ByteArray =
                checkNotNull(delegate.sign(seed.iosData(), challenge.iosData())).iosBytes(64)
            override fun close() { platform.posix.close(fd) }
        }
    }

    internal data class IosMeterSocketConnectResult(
        val fd: Int?,
        val stage: String,
        val errorCode: Int = 0,
        val elapsedMs: Long = 0L,
    )

    private fun openConnectedSocket(host: String, port: Int, timeoutMs: Int, local: String? = null): Int? =
        openConnectedSocketDetailed(host, port, timeoutMs, local).fd

    private fun openConnectedSocketDetailed(
        host: String, port: Int, timeoutMs: Int, local: String? = null,
    ): IosMeterSocketConnectResult = memScoped {
        val started = nowMs()
        fun failed(stage: String, error: Int = 0, fd: Int? = null): IosMeterSocketConnectResult {
            fd?.let { close(it) }
            return IosMeterSocketConnectResult(null, stage, error, nowMs() - started)
        }
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        if (fd < 0) return failed("socket", errno)
        val flags = fcntl(fd, F_GETFL, 0)
        if (flags < 0 || fcntl(fd, F_SETFL, flags or O_NONBLOCK) < 0) return failed("fcntl_nonblocking", errno, fd)

        // 每个连接都禁止 SIGPIPE：仪表中断传输（断线/拒收/RST）时 send() 返回 EPIPE。
        val enabled = alloc<IntVar>().apply { value = 1 }
        if (setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, enabled.ptr, sizeOf<IntVar>().convert()) != 0) {
            return failed("setsockopt_nosigpipe", errno, fd)
        }

        val addr = alloc<sockaddr_in>()
        memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
        addr.sin_family = AF_INET.convert()
        if (local != null) {
            val localIp = parseIpv4NetworkOrder(local) ?: return failed("invalid_local_ip", 0, fd)
            addr.sin_addr.s_addr = localIp
            if (bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) != 0) {
                return failed("bind", errno, fd)
            }
        }
        val ipv4 = parseIpv4NetworkOrder(host) ?: return failed("invalid_remote_ip", 0, fd)
        addr.sin_port = htons(port.toUShort())
        addr.sin_addr.s_addr = ipv4

        val rc = connect(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert())
        if (rc == 0) return IosMeterSocketConnectResult(fd, "connected", 0, nowMs() - started)
        val connectError = errno
        if (connectError != EINPROGRESS) return failed("connect", connectError, fd)

        val pfd = alloc<pollfd>()
        pfd.fd = fd
        pfd.events = POLLOUT.convert()
        val ready = poll(pfd.ptr, 1u, timeoutMs)
        if (ready == 0) return failed("connect_timeout", ETIMEDOUT, fd)
        if (ready < 0) {
            val pollError = errno
            return failed("connect_poll", pollError, fd)
        }
        val soErr = alloc<IntVar>()
        val errLen = alloc<socklen_tVar>()
        errLen.value = sizeOf<IntVar>().convert()
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, soErr.ptr, errLen.ptr) != 0) {
            return failed("getsockopt_so_error", errno, fd)
        }
        if (soErr.value != 0) return failed("connect_so_error", soErr.value, fd)
        IosMeterSocketConnectResult(fd, "connected", 0, nowMs() - started)
    }

    private data class SocketWriteResult(
        val success: Boolean,
        val sent: Int,
        val errorCode: Int = 0,
        val reason: String = "",
    )

    private fun writeAll(fd: Int, bytes: ByteArray, timeoutMs: Int): Boolean =
        writeAllDetailed(fd, bytes, timeoutMs).success

    /**
     * Write to a non-blocking socket until all bytes are accepted or one overall deadline expires.
     * POLLOUT is only a readiness hint: send() may still return EAGAIN, so retry after polling.
     */
    private fun writeAllDetailed(fd: Int, bytes: ByteArray, timeoutMs: Int): SocketWriteResult = memScoped {
        var sent = 0
        val deadlineMs = nowMs() + timeoutMs.coerceAtLeast(1)
        bytes.usePinned { pinned ->
            while (sent < bytes.size) {
                val remainingMs = (deadlineMs - nowMs()).coerceAtLeast(0L)
                if (remainingMs <= 0L) {
                    return SocketWriteResult(false, sent, ETIMEDOUT, "write_timeout")
                }

                val pfd = alloc<pollfd>()
                pfd.fd = fd
                pfd.events = POLLOUT.convert()
                val ready = poll(pfd.ptr, 1u, remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                if (ready == 0) {
                    return SocketWriteResult(false, sent, ETIMEDOUT, "poll_timeout")
                }
                if (ready < 0) {
                    val pollError = errno
                    if (pollError == EINTR) continue
                    return SocketWriteResult(false, sent, pollError, "poll_error")
                }

                val n = send(fd, pinned.addressOf(sent), (bytes.size - sent).convert(), 0)
                if (n > 0L) {
                    sent += n.toInt()
                    continue
                }
                if (n == 0L) {
                    return SocketWriteResult(false, sent, 0, "send_closed")
                }

                val sendError = errno
                if (sendError == EINTR || sendError == EAGAIN || sendError == EWOULDBLOCK) {
                    // The socket can become non-writable between poll() and send(). Retry
                    // within the same overall deadline instead of failing the whole transfer.
                    continue
                }
                return SocketWriteResult(false, sent, sendError, "send_error")
            }
        }
        SocketWriteResult(true, sent)
    }

    private fun readAvailable(fd: Int, timeoutMs: Int, maxBytes: Int): ByteArray = memScoped {
        val pfd = alloc<pollfd>()
        pfd.fd = fd
        pfd.events = POLLIN.convert()
        if (poll(pfd.ptr, 1u, timeoutMs) <= 0) return ByteArray(0)
        val buf = ByteArray(maxBytes)
        val n = buf.usePinned { pinned ->
            recv(fd, pinned.addressOf(0), maxBytes.convert(), 0)
        }
        if (n <= 0) ByteArray(0) else buf.copyOf(n.toInt())
    }

    private fun parseIpv4NetworkOrder(host: String): UInt? {
        val parts = host.trim().split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return null }
        return (octets[0] or (octets[1] shl 8) or (octets[2] shl 16) or (octets[3] shl 24)).toUInt()
    }

    private fun htons(v: UShort): UShort {
        val x = v.toInt()
        return (((x and 0xFF) shl 8) or ((x ushr 8) and 0xFF)).toUShort()
    }
}

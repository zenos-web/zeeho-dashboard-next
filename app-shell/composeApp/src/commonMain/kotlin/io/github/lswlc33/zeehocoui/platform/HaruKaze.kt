package io.github.lswlc33.zeehocoui.platform

import io.github.lswlc33.zeehocoui.data.AppFailure
import kotlinx.serialization.json.*
import okio.Buffer
import okio.GzipSource
import okio.buffer
import kotlin.io.encoding.Base64

public const val HKTP_PORT = 10088
public const val HKP_LIMIT = 8 * 1024 * 1024
public const val HK_KEY_LIMIT = 4096

/** Each connection belongs to one foreground vehicle session and one local network. */
public interface MeterAppConnection : AutoCloseable {
    public fun readExactly(count: Int): ByteArray
    public fun write(frame: ByteArray)
    public fun sign(seed: ByteArray, challenge: ByteArray): ByteArray
}

internal data class MeterApp(val id: String, val name: String, val version: String)
internal class MeterAppChange(val app: MeterApp, val packageBytes: ByteArray? = null, val sha256: String = "")

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.also { require(it.isString) }.content

private fun JsonObject.app(): MeterApp {
    val id = string("id")
    val name = string("name").trim()
    val version = string("version")
    require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{1,31}")) && id != "harukaze-runtime")
    require(name.length in 1..24 && name.none { it.isISOControl() })
    require(version.matches(Regex("[0-9]{1,10}\\.[0-9]{1,10}\\.[0-9]{1,10}")))
    return MeterApp(id, name, version)
}

// Read the same first manifest as hk-install, without extracting anything to disk.
internal fun meterAppPackage(bytes: ByteArray): MeterApp {
    require(bytes.size in 1..HKP_LIMIT)
    val tar = GzipSource(Buffer().write(bytes)).buffer()
    try {
        var total = 0L
        var app: MeterApp? = null
        val paths = mutableSetOf<String>()
        var executable = ""
        for (index in 0..256) {
            val header = tar.readByteArray(512)
            if (header[0] == 0.toByte()) {
                require(executable in paths)
                return requireNotNull(app)
            }
            require(index < 256)
            fun field(start: Int, end: Int) = header.decodeToString(start, end).substringBefore('\u0000')
            val path = field(0, 100)
            val size = field(124, 136).trim().toLong(8)
            require(path.isNotBlank() && !path.startsWith('/') && ".." !in path && "./" !in path && '\\' !in path)
            if (header[156] == '5'.code.toByte() || path.endsWith('/')) {
                require(size == 0L)
                continue
            }
            require(header[156].toInt() in listOf(0, '0'.code) && paths.add(path))
            require(size in 0..(32L * 1024 * 1024 - total))
            total += size
            if (path == "manifest.json") {
                require(size in 1..65536L)
                val manifest = Json.parseToJsonElement(tar.readUtf8(size)).jsonObject
                require(manifest["schema"] == JsonPrimitive(1) && manifest.string("kind") == "process")
                executable = manifest.string("exec")
                require(executable.startsWith("bin/"))
                app = manifest.app()
            } else tar.skip(size)
            tar.skip((512 - size % 512) % 512)
        }
    } finally {
        tar.close()
    }
    error("HKP")
}

/** Unencrypted single-key OpenSSH Ed25519. Keep key material out of strings and saved state. */
internal fun meterAppSeed(file: ByteArray): ByteArray {
    require(file.size in 1..HK_KEY_LIMIT)
    val label = "OPENSSH PRIVATE KEY"
    val begin = "-----BEGIN $label-----".encodeToByteArray()
    val end = "-----END $label-----".encodeToByteArray()
    val n = file.indexOfLast { it.toInt() !in 10..13 } + 1
    require(n > begin.size + end.size && file.copyOfRange(0, begin.size).contentEquals(begin) &&
        file.copyOfRange(n - end.size, n).contentEquals(end))
    var count = 0
    for (i in begin.size until n - end.size) if (file[i].toInt() !in 10..13) file[count++] = file[i]
    val raw = Base64.decode(file, 0, count)
    try {
        var offset = 0
        fun number(): Int {
            var value = 0
            repeat(4) { value = (value shl 8) or (raw[offset++].toInt() and 255) }
            return value
        }
        fun field(): IntRange {
            val size = number()
            require(size in 0..raw.size - offset)
            return (offset until offset + size).also { offset += size }
        }
        fun match(text: String) {
            require(text.all { raw[offset++].toInt() == it.code })
        }
        fun algorithm() {
            require(number() == 11)
            match("ssh-ed25519")
        }
        match("openssh-key-v1\u0000")
        repeat(2) { require(number() == 4); match("none") }
        require(number() == 0 && number() == 1 && number() == 51)
        algorithm()
        val public = field()
        val length = number()
        require(public.count() == 32 && length == raw.size - offset && length % 8 == 0 && number() == number())
        algorithm()
        val inner = field()
        val key = field()
        require(inner.count() == 32 && key.count() == 64)
        require((0..31).all { raw[public.first + it] == raw[inner.first + it] && raw[inner.first + it] == raw[key.first + 32 + it] })
        field() // comment
        val padding = raw.size - offset
        require(padding in 0..7 && (1..padding).all { raw[offset++].toInt() == it })
        return raw.copyOfRange(key.first, key.first + 32)
    } finally { raw.fill(0) }
}

private const val START = 0x10000001
private const val PREPARE = 0x10000002
private const val END = 0x10000003
private const val DATA = 0x10000005
private const val RESET = 0x10000007
private const val UNINSTALL = 0x10000008
private const val STATUS = 0x10000011
private const val HELLO = 0x10000020
private const val AUTH = 0x10000021

internal class HaruKaze(private val connection: MeterAppConnection) {
    private fun send(command: Int, bytes: ByteArray) {
        require(bytes.size <= 65536)
        connection.write(Buffer().writeByte(0x48).writeByte(if (command == DATA) 0 else 1)
            .writeInt(command).writeInt(bytes.size).write(bytes).readByteArray())
    }

    private fun reply(command: Int): JsonObject {
        val header = Buffer().write(connection.readExactly(10))
        require(header.readShort().toInt() == 0x4802 && header.readInt() == (command or Int.MIN_VALUE))
        val size = header.readInt()
        require(size in 1..65536)
        val response = Json.parseToJsonElement(connection.readExactly(size).decodeToString(throwOnInvalidSequence = true)).jsonObject
        when (response.string("code")) {
            "1" -> return response
            "10" -> throw AppFailure("HK_AUTH")
            "4" -> throw AppFailure("HK_SPACE")
            else -> throw AppFailure("HK_REJECTED")
        }
    }

    private fun request(command: Int, body: JsonObject? = null): JsonObject {
        send(command, body?.toString()?.encodeToByteArray() ?: ByteArray(0))
        return reply(command)
    }

    private fun status(): List<MeterApp> {
        val status = request(STATUS)
        require(status.string("protocol") == "HKTP/1")
        val registry = status.getValue("registry").jsonObject
        require(registry["schema"] == JsonPrimitive(1))
        val apps = registry.getValue("apps").jsonArray.map { it.jsonObject.app() }
        require(apps.distinctBy { it.id }.size == apps.size)
        return apps
    }

    fun run(seed: ByteArray, change: MeterAppChange?, expected: List<MeterApp>?): List<MeterApp> {
        val hello = reply(HELLO)
        require(hello.string("proto") == "HKTP/1" && hello.string("auth") == "ed25519")
        val nonce = hello.string("nonce")
        require(nonce.matches(Regex("[a-f0-9]{64}")) && seed.size == 32)
        val signature = connection.sign(seed, "HKTP1-AUTH:$nonce".encodeToByteArray())
        require(signature.size == 64)
        send(AUTH, signature)
        reply(AUTH)
        val before = status()
        if (change == null) return before
        val app = change.app
        val bytes = change.packageBytes
        if (before != expected || (bytes == null && app !in before)) throw AppFailure("STALE_RESULT")
        if (bytes == null) {
            val result = request(UNINSTALL, buildJsonObject { put("appId", app.id) })
            require(result.string("uninstalled") == app.id)
        } else {
            val filename = "${app.id}.hkp"
            require(bytes.size in 1..HKP_LIMIT && change.sha256.matches(Regex("[a-f0-9]{64}")))
            request(RESET)
            val start = request(START, buildJsonObject {
                put("fileName", filename); put("fileSize", bytes.size); put("sha256", change.sha256); put("install", 1)
            })
            val chunk = start.getValue("chunk").jsonPrimitive.int
            require(chunk in 1..65536)
            request(PREPARE)
            for (offset in bytes.indices step chunk) send(DATA, bytes.copyOfRange(offset, minOf(offset + chunk, bytes.size)))
            val end = request(END)
            require(end["installed"] == JsonPrimitive(true) && end.string("file") == filename && end["size"] == JsonPrimitive(bytes.size))
        }
        val after = status()
        require(if (bytes == null) after.none { it.id == app.id } else app in after)
        return after
    }
}

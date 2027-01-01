package app.fgallery.core

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.SAXParserFactory

/** The few S3 requests that the gallery needs, signed with AWS Signature Version 4. */
class S3(endpoint: String, private val bucket: String, private val access: String, private val secret: String) : Target {
    class Failed(val status: Int, message: String) : IOException(message)
    class Found(val key: String, val size: Long, val etag: String, val modified: Instant)
    private class Page(val files: List<Found>, val folders: List<String>, val next: String?)

    private val base = endpoint.trim().trimEnd('/').let { if ("://" in it) it else "https://$it" }
    private val host = base.substringAfter("://")
    private val region = if (host.endsWith(".your-objectstorage.com")) host.substringBefore('.') else "us-east-1"

    /** Everything in the bucket, except folders whose name starts with a dot. Fails as a whole rather than be incomplete. */
    fun listAll(): List<Found> {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val jobs = ExecutorCompletionService<Page>(pool)
            var open = 0
            fun ask(folder: String, next: String?) {
                open++
                jobs.submit(Callable { page(folder, next).let { p -> Page(p.files, p.folders, p.next?.let { "$folder\n$it" }) } })
            }
            ask("", null)
            val all = ArrayList<Found>()
            while (open > 0) {
                val page = try {
                    jobs.take().get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                }
                open--
                all += page.files
                page.folders.filterNot { it.trimEnd('/').substringAfterLast('/').startsWith(".") }.forEach { ask(it, null) }
                page.next?.let { ask(it.substringBefore('\n'), it.substringAfter('\n')) }
            }
            return all
        } finally {
            pool.shutdownNow()
        }
    }

    /** One small request that fails if the address, the bucket or the key is wrong. */
    fun check() {
        page("", null)
    }

    /** The files directly in one folder. */
    fun list(folder: String): List<Found> {
        val all = ArrayList<Found>()
        var next: String? = null
        do {
            val page = page(folder, next)
            all += page.files
            next = page.next
        } while (next != null)
        return all
    }

    /** Everything below a folder. */
    fun listDeep(folder: String): List<Found> = ArrayList<Found>().apply {
        var next: String? = null
        do {
            val page = page(folder, next, deep = true)
            addAll(page.files)
            next = page.next
        } while (next != null)
    }

    fun find(folder: String, name: String) = list(folder).find { it.key == folder + name }

    private fun page(folder: String, next: String?, deep: Boolean = false): Page {
        val query = sortedMapOf("list-type" to "2", "max-keys" to "1000", "prefix" to folder)
        if (!deep) query["delimiter"] = "/"
        if (next != null) query["continuation-token"] = next
        return send("GET", "", query).run { inputStream.use { parse(it) } }
    }

    private fun parse(stream: InputStream): Page {
        val files = ArrayList<Found>()
        val folders = ArrayList<String>()
        var next: String? = null
        SAXParserFactory.newInstance().newSAXParser().parse(stream, object : DefaultHandler() {
            val text = StringBuilder()
            var inFolder = false
            var key = ""
            var size = 0L
            var etag = ""
            var modified = Instant.EPOCH
            override fun startElement(uri: String?, local: String?, name: String, a: Attributes?) {
                text.setLength(0)
                if (name == "CommonPrefixes") inFolder = true
            }
            override fun characters(c: CharArray, start: Int, length: Int) { text.append(c, start, length) }
            override fun endElement(uri: String?, local: String?, name: String) {
                when (name) {
                    "Key" -> key = text.toString()
                    "Size" -> size = text.toString().trim().toLong()
                    "ETag" -> etag = text.toString().trim().trim('"')
                    "LastModified" -> modified = Instant.parse(text.toString().trim())
                    "Contents" -> if (!key.endsWith("/")) files += Found(key, size, etag, modified)
                    "Prefix" -> if (inFolder) folders += text.toString()
                    "CommonPrefixes" -> inFolder = false
                    "NextContinuationToken" -> next = text.toString()
                }
            }
        })
        return Page(files, folders, next)
    }

    /** Null when the file does not exist. */
    fun read(key: String): ByteArray? = try {
        send("GET", key).inputStream.use { it.readBytes() }
    } catch (e: Failed) {
        if (e.status == 404) null else throw e
    }

    /** Downloads beside [target] and moves it there only when it is complete. */
    fun download(key: String, size: Long, target: File, progress: (Long) -> Unit = {}) {
        val part = File.createTempFile("part", null, target.parentFile)
        try {
            var done = 0L
            send("GET", key).inputStream.use { from ->
                part.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = from.read(buffer)
                        if (n < 0) break
                        to.write(buffer, 0, n)
                        done += n
                        progress(done)
                    }
                }
            }
            if (done != size) throw IOException("Got $done of $size bytes")
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            part.delete()
        }
    }

    fun write(key: String, data: ByteArray, type: String) {
        send("PUT", key, body = data, type = type).inputStream.close()
    }

    override fun head(key: String): Bucket.Head? = try {
        send("HEAD", key).run { Bucket.Head(contentLengthLong, (getHeaderField("ETag") ?: "").trim('"')).also { inputStream.close() } }
    } catch (e: Failed) {
        if (e.status == 404) null else throw e
    }

    /** Copies inside the bucket, without a download. */
    override fun copy(from: String, to: String) {
        val answer = send("PUT", to, body = ByteArray(0), extra = mapOf("x-amz-copy-source" to path(from)), wait = 15 * 60_000)
            .inputStream.use { it.readBytes().decodeToString() }
        // A copy that fails half way is still answered with "200 OK".
        if ("<Error>" in answer) throw IOException("The bucket could not copy the file")
    }

    override fun delete(key: String) {
        send("DELETE", key).run { if (responseCode != 204) inputStream.close() }
    }

    private fun sum(md5: ByteArray) = "content-md5" to Base64.getEncoder().encodeToString(md5)
    // The same name and form that rclone uses for the time of a file.
    private fun time(modified: Long) = "x-amz-meta-mtime" to "${modified / 1000}"
    private fun HttpURLConnection.etag() = (getHeaderField("ETag") ?: "").trim('"').also { inputStream.close() }
    private fun HttpURLConnection.text() = inputStream.use { it.readBytes().decodeToString() }

    override fun put(key: String, file: File, md5: ByteArray, type: String, modified: Long) =
        send("PUT", key, type = type, extra = mapOf(sum(md5), time(modified)), wait = 120_000, file = Piece(file, 0, file.length())).etag()

    override fun begin(key: String, type: String, modified: Long) =
        send("POST", key, mapOf("uploads" to ""), ByteArray(0), type, mapOf(time(modified))).text()
            .let { Regex("<UploadId>(.*?)</UploadId>").find(it)?.groupValues?.get(1) } ?: throw IOException("The bucket did not begin the upload")

    override fun part(key: String, upload: String, number: Int, file: File, start: Long, length: Long, md5: ByteArray) =
        send("PUT", key, mapOf("partNumber" to "$number", "uploadId" to upload), extra = mapOf(sum(md5)), wait = 120_000, file = Piece(file, start, length)).etag()

    override fun finish(key: String, upload: String, etags: List<String>): String {
        val body = etags.withIndex().joinToString("", "<CompleteMultipartUpload>", "</CompleteMultipartUpload>") { (i, e) -> "<Part><PartNumber>${i + 1}</PartNumber><ETag>\"$e\"</ETag></Part>" }
        val answer = send("POST", key, mapOf("uploadId" to upload), body.toByteArray(), "application/xml", wait = 15 * 60_000).text()
        if ("<Error>" in answer) throw IOException("The bucket could not join the parts")
        return Regex("<ETag>(.*?)</ETag>").find(answer)?.groupValues?.get(1)?.replace("&quot;", "")?.replace("&#34;", "")?.trim('"') ?: ""
    }

    override fun abort(key: String, upload: String) {
        send("DELETE", key, mapOf("uploadId" to upload)).run { if (responseCode != 204) inputStream.close() }
    }

    private class Piece(val file: File, val start: Long, val length: Long)

    /** The bucket's own cleanup rules as XML, or null if it has none. */
    fun rules(): String? = try {
        send("GET", "", mapOf("lifecycle" to "")).inputStream.use { it.readBytes().decodeToString() }.takeIf { "<Rule>" in it }
    } catch (e: Failed) {
        if (e.status == 404) null else throw e
    }

    /** Lets the bucket erase versions that were replaced or deleted [days] ago. Files as they are now are not touched. */
    fun eraseOldVersions(days: Int) {
        // Saving rules replaces all that are there.
        if (rules() != null) throw IOException("The bucket already has rules")
        val body = ("<LifecycleConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Rule><ID>f-gallery-old-versions</ID><Filter><Prefix></Prefix></Filter>" +
            "<Status>Enabled</Status><NoncurrentVersionExpiration><NoncurrentDays>$days</NoncurrentDays></NoncurrentVersionExpiration></Rule></LifecycleConfiguration>").toByteArray()
        val sum = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(body))
        send("PUT", "", mapOf("lifecycle" to ""), body, "application/xml", mapOf("content-md5" to sum)).run { if (responseCode != 204) inputStream.close() }
        if (oldVersionDays(rules()) != days) throw IOException("The bucket did not keep the rule")
    }

    private fun send(method: String, key: String, query: Map<String, String> = emptyMap(), body: ByteArray? = null, type: String? = null,
                     extra: Map<String, String> = emptyMap(), wait: Int = 30_000, file: Piece? = null): HttpURLConnection {
        val now = Instant.now()
        val hash = if (body == null) UNSIGNED else hex(sha256(body))
        val headers = sortedMapOf("host" to host, "x-amz-content-sha256" to hash, "x-amz-date" to STAMP.format(now))
        headers.putAll(extra)
        val signature = sign(method, key, query, headers, hash, now)
        val url = base + path(key) + if (query.isEmpty()) "" else "?" + join(query)
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000
        c.readTimeout = wait
        headers.forEach { (k, v) -> if (k != "host") c.setRequestProperty(k, v) }
        c.setRequestProperty("Authorization",
            "AWS4-HMAC-SHA256 Credential=$access/${scope(now)}, SignedHeaders=${headers.keys.joinToString(";")}, Signature=$signature")
        // Otherwise Android asks for gzip and hides the real length.
        c.setRequestProperty("Accept-Encoding", "identity")
        if (body != null) {
            c.doOutput = true
            if (type != null) c.setRequestProperty("Content-Type", type)
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        if (file != null) {
            c.doOutput = true
            if (type != null) c.setRequestProperty("Content-Type", type)
            c.setFixedLengthStreamingMode(file.length)
            java.io.RandomAccessFile(file.file, "r").use { from ->
                from.seek(file.start)
                c.outputStream.use { to ->
                    val buffer = ByteArray(1 shl 16)
                    var left = file.length
                    while (left > 0) {
                        val n = from.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (n < 0) throw IOException("The file has become shorter")
                        to.write(buffer, 0, n)
                        left -= n
                    }
                }
            }
        }
        val status = c.responseCode
        if (status !in 200..299) {
            val answer = c.errorStream?.use { it.readBytes().decodeToString() } ?: ""
            val code = Regex("<Code>(.*?)</Code>").find(answer)?.groupValues?.get(1)
            throw Failed(status, listOfNotNull("HTTP $status", code).joinToString(" "))
        }
        return c
    }

    /** An address that works without the keys for some hours, for the video player. */
    fun link(key: String, now: Instant = Instant.now(), seconds: Int = 6 * 3600): String {
        val query = sortedMapOf(
            "X-Amz-Algorithm" to "AWS4-HMAC-SHA256",
            "X-Amz-Credential" to "$access/${scope(now)}",
            "X-Amz-Date" to STAMP.format(now),
            "X-Amz-Expires" to "$seconds",
            "X-Amz-SignedHeaders" to "host",
        )
        val signature = sign("GET", key, query, sortedMapOf("host" to host), UNSIGNED, now)
        return base + path(key) + "?" + join(query) + "&X-Amz-Signature=" + signature
    }

    private fun sign(method: String, key: String, query: Map<String, String>, headers: Map<String, String>, hash: String, now: Instant): String {
        val request = listOf(method, path(key), join(query), headers.entries.joinToString("") { "${it.key}:${it.value}\n" },
            headers.keys.joinToString(";"), hash).joinToString("\n")
        val text = "AWS4-HMAC-SHA256\n${STAMP.format(now)}\n${scope(now)}\n${hex(sha256(request.toByteArray()))}"
        val signing = listOf(DAY.format(now), region, "s3", "aws4_request").fold("AWS4$secret".toByteArray()) { k, part -> hmac(k, part) }
        return hex(hmac(signing, text))
    }

    private fun scope(now: Instant) = "${DAY.format(now)}/$region/s3/aws4_request"
    private fun path(key: String) = "/" + encode(bucket) + if (key.isEmpty()) "" else "/" + key.split("/").joinToString("/", transform = ::encode)
    private fun join(query: Map<String, String>) = query.toSortedMap().entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }

    companion object {
        private const val UNSIGNED = "UNSIGNED-PAYLOAD"
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
        private const val DIGITS = "0123456789abcdef"

        /** After how many days the rules erase old versions, in the whole bucket. Null if they do not. */
        fun oldVersionDays(rules: String?): Int? = rules?.let { Regex("<Rule>.*?</Rule>", RegexOption.DOT_MATCHES_ALL).findAll(it) }?.map { it.value }
            ?.filter { Regex("<Status>\\s*Enabled\\s*</Status>") in it && !Regex("<Prefix>[^<]+</Prefix>").containsMatchIn(it) && "<Tag>" !in it }
            ?.firstNotNullOfOrNull { Regex("<NoncurrentDays>\\s*(\\d+)\\s*</NoncurrentDays>").find(it)?.groupValues?.get(1)?.toInt() }

        fun encode(text: String) = buildString {
            for (b in text.toByteArray()) {
                val c = b.toInt().toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~") append(c)
                else append('%').append(DIGITS[b.toInt() shr 4 and 15].uppercaseChar()).append(DIGITS[b.toInt() and 15].uppercaseChar())
            }
        }

        fun hex(data: ByteArray) = buildString { for (b in data) append(DIGITS[b.toInt() shr 4 and 15]).append(DIGITS[b.toInt() and 15]) }
        private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        private fun hmac(key: ByteArray, text: String) =
            Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.toByteArray()) }
    }
}

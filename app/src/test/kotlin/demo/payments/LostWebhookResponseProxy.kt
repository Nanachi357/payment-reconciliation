package demo.payments

import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One test-only delivery: consume the full upstream response, then send zero bytes downstream. */
class LostWebhookResponseProxy(upstreamPort: Int) : AutoCloseable {
    data class ForwardedWebhook(val body: ByteArray, val signature: String, val response: HttpResponse<ByteArray>)

    private val listener = ServerSocket().apply {
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        soTimeout = 15_000
    }
    val port: Int = listener.localPort
    @Volatile private var downstream: Socket? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val completion = executor.submit<ForwardedWebhook> {
        listener.accept().use { socket ->
            downstream = socket
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            require(readLine(input) == "POST /webhooks/provider HTTP/1.1")
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
            }
            val length = headers.getValue("content-length").toInt()
            require(length in 1..4096)
            val body = input.readNBytes(length)
            require(body.size == length)
            val signature = headers.getValue("x-demo-signature")
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$upstreamPort/webhooks/provider"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Demo-Signature", signature)
                    .header("X-Test-Delivery", headers.getValue("x-test-delivery"))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
                val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                check(response.statusCode() == 200) { "Upstream failed: ${response.statusCode()}" }
                check(response.body().toString(Charsets.UTF_8) == """{"result":"credited"}""")
                // BodyHandlers.ofByteArray has consumed the complete upstream body.
                // The Spring transaction has committed before the controller produced it.
                // Never obtain the downstream output stream, so not even headers escape.
                ForwardedWebhook(body, signature, response)
            }
        } // Actual transport failure: close the sender's TCP connection without a response.
    }

    fun awaitDroppedResponse(): ForwardedWebhook = completion.get(20, TimeUnit.SECONDS)

    override fun close() {
        listener.close() // Unblock accept if the test failed before sending.
        downstream?.close()
        completion.cancel(true)
        executor.shutdownNow()
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "Webhook proxy did not stop" }
    }

    private fun readLine(input: BufferedInputStream): String {
        val line = StringBuilder()
        while (line.length < 8192) {
            val byte = input.read()
            check(byte != -1) { "Unexpected EOF in request headers" }
            if (byte == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(byte.toChar())
        }
        error("Request header too long")
    }
}

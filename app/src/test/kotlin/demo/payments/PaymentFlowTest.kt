package demo.payments

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import demo.provider.ProviderApplication
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import java.net.URI
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(WebhookDeliveryTestConfiguration::class)
class PaymentFlowTest {
    companion object {
        val db = PostgreSQLContainer("postgres:16.11-alpine")
        val providerDb = PostgreSQLContainer("postgres:16.11-alpine")
        @Volatile var realProviderPort = 0
        @Volatile var statementOverride: ((String) -> Pair<Int, String>)? = null
        val statementRequests = CopyOnWriteArrayList<String>()
        private val forwardingClient = HttpClient.newHttpClient()
        // Faults are injected at the HTTP boundary; the ordinary path forwards to
        // the real simulator with its own PostgreSQL database.
        val statementServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/provider/settlements") { exchange ->
                val query = exchange.requestURI.rawQuery
                statementRequests.add(query)
                val (status, body) = statementOverride?.invoke(query) ?: forwardStatement(query)
                val bytes = body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
            start()
        }
        fun forwardStatement(query: String): Pair<Int, String> {
            val response = forwardingClient.send(HttpRequest.newBuilder(
                URI.create("http://localhost:$realProviderPort/provider/settlements?$query"))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString())
            return response.statusCode() to response.body()
        }
        @DynamicPropertySource @JvmStatic fun config(registry: DynamicPropertyRegistry) {
            // Start before Spring resolves datasource properties (PER_CLASS test lifecycle).
            // Testcontainers/Ryuk removes these singleton containers when the test JVM exits.
            db.start()
            providerDb.start()
            registry.add("spring.datasource.url", db::getJdbcUrl)
            registry.add("spring.datasource.username", db::getUsername)
            registry.add("spring.datasource.password", db::getPassword)
            registry.add("demo.signing-key") { "demo-signing-key" }
            registry.add("demo.provider-base-url") { "http://127.0.0.1:${statementServer.address.port}" }
            registry.add("demo.reconciliation-page-size") { 2 }
        }
        const val GOLDEN = """{"event_id":"evt-100","type":"payment.settled","provider_ref":"cap-100","payment_id":"p-100","amount_minor":1250,"currency":"EUR"}"""
        const val SIGNATURE = "9b824e04c70bf168e75bbb728e6816002e11e9826971b1608dc5579d9cd3677a"
    }
    @LocalServerPort var port = 0
    @Autowired lateinit var payments: PaymentService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var webhookDeliveryProbe: WebhookDeliveryProbe
    lateinit var provider: ConfigurableApplicationContext
    var providerPort = 0
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @BeforeAll fun startProvider() {
        provider = SpringApplicationBuilder(ProviderApplication::class.java).run(
            "--server.port=0", "--spring.datasource.url=${providerDb.jdbcUrl}",
            "--spring.datasource.username=${providerDb.username}", "--spring.datasource.password=${providerDb.password}",
            "--spring.flyway.locations=classpath:db/provider", "--demo.signing-key=demo-signing-key",
            "--demo.webhook-url=http://localhost:$port/webhooks/provider")
        providerPort = (provider as ServletWebServerApplicationContext).webServer.port
        realProviderPort = providerPort
    }
    @AfterAll fun stopProvider() {
        if (::provider.isInitialized) provider.close()
        statementServer.stop(0)
        (statementServer.executor as java.util.concurrent.ExecutorService).shutdownNow()
    }
    @BeforeEach fun reset() {
        jdbc.execute("TRUNCATE exceptions,webhook_receipts,credits,payments RESTART IDENTITY CASCADE")
        provider.getBean(JdbcTemplate::class.java).execute("TRUNCATE settlements RESTART IDENTITY")
        statementOverride = null
        statementRequests.clear()
    }
    fun call(method: String, path: String, body: String?=null, signature: String?=null, targetPort: Int=port): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI.create("http://localhost:$targetPort$path")).timeout(Duration.ofSeconds(30))
        b.header("Content-Type","application/json")
        if (signature != null) b.header("X-Demo-Signature",signature)
        b.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        return client.send(b.build(),HttpResponse.BodyHandlers.ofString())
    }
    fun sign(body: String): String {
        val mac=Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("demo-signing-key".toByteArray(),"HmacSHA256"))
        return mac.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    fun register(id: String="p-100", amount: Long=1250) = call("PUT","/payments/$id","""{"amount_minor":$amount,"currency":"EUR"}""")
    fun webhook(body: String=GOLDEN) = call("POST","/webhooks/provider",body,sign(body))
    fun count(table: String) = jdbc.queryForObject("SELECT count(*) FROM $table",Long::class.java)!!
    fun result(response: HttpResponse<String>, code: Int, result: String) {
        assertEquals(code,response.statusCode(),response.body())
        assertEquals(result,mapper.readTree(response.body())["result"].asText())
    }
    fun total() = jdbc.queryForObject("SELECT COALESCE(sum(amount_minor),0) FROM credits", Long::class.java)!!
    fun assertSummary(response: HttpResponse<String>, scanned: Long, credited: Long, already: Long, exceptions: Long) {
        assertEquals(200, response.statusCode(), response.body())
        assertEquals(mapper.readTree("""{"scanned":$scanned,"credited":$credited,"already_credited":$already,"exceptions":$exceptions}"""),
            mapper.readTree(response.body()))
    }
    fun settle(ref: String, paymentId: String, amount: Long = 1250, currency: String = "EUR") {
        val body = """{"payment_id":"$paymentId","amount_minor":$amount,"currency":"$currency"}"""
        assertEquals(201, call("PUT", "/demo/settlements/$ref", body, targetPort=providerPort).statusCode())
    }
    fun seedThree() {
        (1..3).forEach { i -> register("page-$i"); settle("ref-$i", "page-$i") }
    }

    @Test fun `P1 registration contract and initial empty journal`() {
        assertEquals(201,register().statusCode())
        assertEquals(201,register("p-101").statusCode())
        val repeat=register()
        assertEquals(200,repeat.statusCode())
        assertEquals("pending",mapper.readTree(repeat.body())["state"].asText())
        assertTrue(mapper.readTree(repeat.body())["credit"].isNull)
        assertEquals(409,register(amount=1251).statusCode())
        assertEquals(404,call("GET","/payments/unknown").statusCode())
        assertEquals(2L,count("payments"))
        assertEquals(0L,count("credits"))
    }

    @ParameterizedTest
    @ValueSource(strings=[
        "{}", "null", "[]", "{", "{\"amount_minor\":0,\"currency\":\"EUR\"}",
        "{\"amount_minor\":1000000001,\"currency\":\"EUR\"}",
        "{\"amount_minor\":12.5,\"currency\":\"EUR\"}",
        "{\"amount_minor\":1250.0,\"currency\":\"EUR\"}",
        "{\"amount_minor\":\"1250\",\"currency\":\"EUR\"}",
        "{\"amount_minor\":1250,\"currency\":\"USD\"}",
        "{\"amount_minor\":1250,\"currency\":\"EUR\"} {}"
    ])
    fun `invalid registration returns 422 without writes`(body: String) {
        assertEquals(422,call("PUT","/payments/p-100",body).statusCode())
        assertEquals(0L,count("payments"))
    }

    @Test fun `full P2 uses simulator signature and yields 1250 then 2500 then 2500`() {
        register(); register("p-101")
        for ((ref,id) in listOf("cap-100" to "p-100","cap-101" to "p-101")) {
            val body="""{"payment_id":"$id","amount_minor":1250,"currency":"EUR"}"""
            assertEquals(201,call("PUT","/demo/settlements/$ref",body,targetPort=providerPort).statusCode())
        }
        result(call("POST","/demo/settlements/cap-100/deliver","""{"event_id":"evt-100"}""",targetPort=providerPort),200,"credited")
        val settled=mapper.readTree(call("GET","/payments/p-100").body())
        assertEquals("settled",settled["state"].asText())
        assertEquals(1250L,settled["credit"]["amount_minor"].asLong())
        assertEquals("webhook",settled["credit"]["source"].asText())
        assertEquals("cap-100",settled["credit"]["provider_ref"].asText())
        assertEquals("pending",mapper.readTree(call("GET","/payments/p-101").body())["state"].asText())
        assertEquals(1L,count("webhook_receipts")); assertEquals(1L,count("credits"))
        assertEquals(1250L,jdbc.queryForObject("SELECT sum(amount_minor) FROM credits",Long::class.java)!!)
        // Ordinary retry after success; the separate P6 transport test drops the response.
        result(call("POST","/demo/settlements/cap-100/deliver","""{"event_id":"evt-100"}""",targetPort=providerPort),200,"duplicate")
        assertEquals(1L,count("credits"))
        assertEquals(2L,provider.getBean(JdbcTemplate::class.java).queryForObject("SELECT count(*) FROM settlements",Long::class.java)!!)
        assertSummary(call("POST", "/reconciliation-runs"), 2, 1, 1, 0)
        assertEquals(2500L, total())
        val recovered = mapper.readTree(call("GET", "/payments/p-101").body())
        assertEquals("settled", recovered["state"].asText())
        assertEquals("reconciliation", recovered["credit"]["source"].asText())
        assertEquals("cap-101", recovered["credit"]["provider_ref"].asText())
        assertSummary(call("POST", "/reconciliation-runs"), 2, 0, 2, 0)
        assertEquals(2500L, total())
        assertEquals(2L, count("credits"))
        assertEquals(1L, count("webhook_receipts"))
    }

    @Test fun `literal HMAC vector and validation before parsing`() {
        assertEquals(SIGNATURE,sign(GOLDEN))
        register()
        assertEquals(401,call("POST","/webhooks/provider","{",SIGNATURE).statusCode())
        assertEquals(401,call("POST","/webhooks/provider",GOLDEN.replace("1250","1251"),SIGNATURE).statusCode())
        assertEquals(401,call("POST","/webhooks/provider",GOLDEN).statusCode())
        assertEquals(0L,count("webhook_receipts"))
        assertEquals(422,webhook("{").statusCode())
        result(call("POST","/webhooks/provider",GOLDEN,SIGNATURE),200,"credited")
    }

    @Test fun `semantic duplicates new event and durable conflict diagnostics`() {
        register()
        result(webhook(),200,"credited")
        result(webhook(mapper.readTree(GOLDEN).toPrettyString()),200,"duplicate")
        result(webhook(GOLDEN.replace("evt-100","evt-101")),200,"already_credited")
        result(webhook(GOLDEN.replace("1250","1251")),409,"event_conflict")
        result(webhook(GOLDEN.replace("1250","1251")),409,"event_conflict")
        assertEquals(2L,count("webhook_receipts"));assertEquals(1L,count("credits"));assertEquals(1L,count("exceptions"))
        assertEquals("event_conflict",mapper.readTree(call("GET","/exceptions").body())[0]["reason"].asText())
    }

    @Test fun `business discrepancies cannot add a credit`() {
        register();register("p-101")
        result(webhook(),200,"credited")
        val cases=listOf(
            GOLDEN.replace("\"p-100\"","\"unknown\"") to "unknown_payment",
            GOLDEN.replace("1250","1251") to "amount_mismatch",
            GOLDEN.replace("EUR","USD") to "currency_mismatch",
            GOLDEN.replace("cap-100","cap-other") to "payment_ref_conflict",
            GOLDEN.replace("\"p-100\"","\"p-101\"") to "provider_ref_conflict")
        cases.forEachIndexed { i,(body,reason) ->
            val event=body.replace("evt-100","bad-$i")
            result(webhook(event),200,"exception")
            result(webhook(event),200,"duplicate")
            assertEquals(1L,jdbc.queryForObject("SELECT count(*) FROM exceptions WHERE reason=?",Long::class.java,reason)!!)
        }
        assertEquals(1L,count("credits"));assertEquals(5L,count("exceptions"))
    }

    @Test fun `database failure rolls back business changes and receipt then retry succeeds`() {
        register()
        jdbc.execute("""CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''injected failure''; END';""")
        jdbc.execute("CREATE TRIGGER fail_receipt BEFORE INSERT ON webhook_receipts FOR EACH ROW EXECUTE FUNCTION fail_receipt()")
        try {
            assertEquals(503,webhook().statusCode())
            assertEquals(0L,count("webhook_receipts"));assertEquals(0L,count("credits"))
            assertEquals("pending",mapper.readTree(call("GET","/payments/p-100").body())["state"].asText())
        } finally {
            jdbc.execute("DROP TRIGGER fail_receipt ON webhook_receipts")
            jdbc.execute("DROP FUNCTION fail_receipt()")
        }
        result(webhook(),200,"credited")
    }

    @Test fun lostWebhookResponseAfterCommitIsSafelyRetried() {
        val paymentId = "p-p6-lost-response"
        val eventId = "evt-p6-lost-response"
        val providerRef = "cap-p6-lost-response"
        val deliveryTag = UUID.randomUUID().toString()
        assertEquals(201, register(paymentId).statusCode())
        val body = """{"event_id":"$eventId","type":"payment.settled","provider_ref":"$providerRef","payment_id":"$paymentId","amount_minor":1250,"currency":"EUR"}""".toByteArray(Charsets.UTF_8)
        val signature = sign(body.toString(Charsets.UTF_8))
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT (SELECT count(*) FROM credits), (SELECT count(*) FROM webhook_receipts)").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(0L, rows.getLong(1)); assertEquals(0L, rows.getLong(2))
                }
            }
        }
        LostWebhookResponseProxy(port).use { proxy ->
            // A raw TCP sender has no HTTP-library retry policy. One write, one read,
            // and no HTTP response bytes (EOF/reset), never a synthetic HTTP 500.
            Socket().use { sender ->
                sender.connect(InetSocketAddress("127.0.0.1", proxy.port), 5_000)
                sender.soTimeout = 15_000
                val headers = "POST /webhooks/provider HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${proxy.port}\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\nX-Demo-Signature: $signature\r\n" +
                    "X-Test-Delivery: $deliveryTag\r\nConnection: close\r\n\r\n"
                sender.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(body); flush() }
                try {
                    assertEquals(-1, sender.getInputStream().read(), "Sender must receive no HTTP status or headers")
                } catch (failure: IOException) {
                    assertFalse(failure is SocketTimeoutException, "Expected actual connection closure, not a timeout")
                }
            }
            val forwarded = proxy.awaitDroppedResponse() // Bounded completion event, no sleeps.
            assertArrayEquals(body, forwarded.body)
            assertEquals(signature, forwarded.signature)
            assertEquals(200, forwarded.response.statusCode())
            assertEquals("""{"result":"credited"}""", forwarded.response.body().toString(Charsets.UTF_8))
            assertEquals(1, webhookDeliveryProbe.count(deliveryTag), "Exactly one application arrival before manual retry")

            // This opens a NEW physical JDBC connection, outside the HTTP transaction.
            // A visible credited receipt and credit here prove commit preceded retry.
            val beforeRetry = committedWebhookSnapshot(eventId, paymentId)
            assertEquals("credited", beforeRetry["receipt_result"])
            assertEquals(1L, beforeRetry["receipt_count"])
            assertEquals(1L, beforeRetry["credit_count"])
            assertEquals(1250L, beforeRetry["amount_minor"])
            assertEquals(1250L, beforeRetry["total_minor"])
            assertEquals(providerRef, beforeRetry["provider_ref"])
            assertEquals("webhook", beforeRetry["source"])
            assertEquals("settled", beforeRetry["state"])
            println("P6 before manual retry: upstream=200/credited, sender=no HTTP response, app_arrivals=1, db=$beforeRetry")

            val retry = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/webhooks/provider"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-Demo-Signature", signature).header("X-Test-Delivery", deliveryTag)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString())
            result(retry, 200, "duplicate")
            assertEquals(2, webhookDeliveryProbe.count(deliveryTag))
            val afterRetry = committedWebhookSnapshot(eventId, paymentId)
            assertEquals(beforeRetry, afterRetry, "Retry must preserve the same row IDs, timestamps, amount, source and original receipt result")
            println("P6 after manual retry: response=200/duplicate, app_arrivals=2, unchanged_db=$afterRetry")
        }
    }

    private fun committedWebhookSnapshot(eventId: String, paymentId: String): Map<String, Any?> =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { connection ->
            assertTrue(connection.autoCommit)
            connection.prepareStatement("""SELECT r.result AS receipt_result, r.received_at,
                c.id AS credit_id, c.created_at, c.amount_minor, c.provider_ref, c.source, p.state,
                (SELECT count(*) FROM webhook_receipts) AS receipt_count,
                (SELECT count(*) FROM credits) AS credit_count,
                (SELECT sum(amount_minor)::bigint FROM credits) AS total_minor
                FROM webhook_receipts r CROSS JOIN payments p JOIN credits c USING (payment_id)
                WHERE r.event_id=? AND p.payment_id=?""").use { statement ->
                statement.setString(1, eventId); statement.setString(2, paymentId)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next(), "Committed receipt/credit must be visible before retry")
                    val snapshot = (1..rows.metaData.columnCount).associate { column ->
                        rows.metaData.getColumnLabel(column) to rows.getObject(column)
                    }
                    assertFalse(rows.next())
                    snapshot
                }
            }
        }

    @Test fun `P3 ten simultaneous webhooks race with reconciliation without double credit`() {
        register()
        settle("cap-100", "p-100")
        val barrier=CyclicBarrier(11)
        val executor=Executors.newFixedThreadPool(11)
        try {
            val futures=(1..10).map { executor.submit<HttpResponse<String>> { barrier.await(15,TimeUnit.SECONDS);webhook() } }
            val reconciliation = executor.submit<HttpResponse<String>> {
                barrier.await(15, TimeUnit.SECONDS)
                call("POST", "/reconciliation-runs")
            }
            val responses=futures.map { it.get(45,TimeUnit.SECONDS) }
            responses.forEach { assertEquals(200,it.statusCode(),it.body()) }
            val run = reconciliation.get(45, TimeUnit.SECONDS)
            assertEquals(200, run.statusCode(), run.body())
            val n = mapper.readTree(run.body())
            assertEquals(1L, n["scanned"].asLong())
            assertEquals(0L, n["exceptions"].asLong())
            val creditedWebhooks = responses.count { mapper.readTree(it.body())["result"].asText()=="credited" }
            assertEquals(1L, creditedWebhooks + n["credited"].asLong())
            assertEquals(1L, n["credited"].asLong() + n["already_credited"].asLong())
            assertEquals(1, responses.count { mapper.readTree(it.body())["result"].asText() in setOf("credited", "already_credited") })
            assertEquals(9,responses.count { mapper.readTree(it.body())["result"].asText()=="duplicate" })
            assertEquals(1L,count("webhook_receipts"));assertEquals(1L,count("credits"))
            assertEquals(1250L, total())
            val source = mapper.readTree(call("GET", "/payments/p-100").body())["credit"]["source"].asText()
            assertTrue(source in setOf("webhook", "reconciliation"))
            result(webhook(GOLDEN.replace("evt-100", "evt-new")), 200, "already_credited")
            assertEquals(2L, count("webhook_receipts")); assertEquals(1L, count("credits"))
            assertEquals(1250L, total())
        } finally { executor.shutdownNow() }
    }

    @Test fun `reconciliation reads all pages with a fixed snapshot and restarts at zero`() {
        seedThree()
        assertSummary(call("POST", "/reconciliation-runs"), 3, 3, 0, 0)
        assertEquals(listOf("after=0&limit=2", "after=2&limit=2&snapshot_max=3"), statementRequests.toList())
        assertEquals(3750L, total())
        statementRequests.clear()
        assertSummary(call("POST", "/reconciliation-runs"), 3, 0, 3, 0)
        assertEquals("after=0&limit=2", statementRequests.first())
        assertEquals(3L, count("credits"))
        assertEquals(0L, count("webhook_receipts"))
    }

    @Test fun `P7 failed second page retains committed first page and retry recovers exactly three credits`() {
        seedThree()
        statementOverride = { query -> if (query.startsWith("after=0&")) forwardStatement(query) else 503 to "{}" }
        val failed = call("POST", "/reconciliation-runs")
        assertEquals(503, failed.statusCode(), failed.body())
        val partial = mapper.readTree(failed.body())
        assertTrue(partial["incomplete"].asBoolean())
        assertEquals("provider_unavailable", partial["error"].asText())
        assertEquals(mapper.readTree("""{"scanned":2,"credited":2,"already_credited":0,"exceptions":0}"""), partial["summary"])
        assertEquals(2L, count("credits")); assertEquals(2500L, total())
        statementOverride = null
        assertSummary(call("POST", "/reconciliation-runs"), 3, 1, 2, 0)
        assertEquals(3L, count("credits")); assertEquals(3750L, total())
    }

    @Test fun `settlement created after snapshot is picked up only by the next run`() {
        seedThree()
        register("page-4")
        var inserted = false
        statementOverride = { query ->
            val response = forwardStatement(query)
            if (!inserted) { settle("ref-4", "page-4"); inserted = true }
            response
        }
        assertSummary(call("POST", "/reconciliation-runs"), 3, 3, 0, 0)
        assertEquals(3750L, total())
        assertTrue(statementRequests.last().contains("snapshot_max=3"))
        assertEquals("pending", mapper.readTree(call("GET", "/payments/page-4").body())["state"].asText())
        statementOverride = null
        assertSummary(call("POST", "/reconciliation-runs"), 4, 1, 3, 0)
        assertEquals(5000L, total())
    }

    @Test fun `repeated statement exceptions are deduplicated and current payment state is rechecked`() {
        settle("orphan-ref", "missing")
        assertSummary(call("POST", "/reconciliation-runs"), 1, 0, 0, 1)
        assertSummary(call("POST", "/reconciliation-runs"), 1, 0, 0, 1)
        assertEquals(1L, count("exceptions")); assertEquals(0L, count("credits"))
        register("missing")
        assertSummary(call("POST", "/reconciliation-runs"), 1, 1, 0, 0)
        assertEquals(1L, count("exceptions")); assertEquals(1250L, total())
    }

    @Test fun `database failure rolls back a complete reconciliation page before reporting counters`() {
        seedThree()
        jdbc.execute("""CREATE FUNCTION fail_second_credit() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN IF NEW.payment_id = ''page-2'' THEN RAISE EXCEPTION ''injected failure''; END IF; RETURN NEW; END';""")
        jdbc.execute("CREATE TRIGGER fail_second_credit BEFORE INSERT ON credits FOR EACH ROW EXECUTE FUNCTION fail_second_credit()")
        try {
            val response = call("POST", "/reconciliation-runs")
            assertEquals(503, response.statusCode(), response.body())
            val n = mapper.readTree(response.body())
            assertTrue(n["incomplete"].asBoolean())
            assertEquals("database_unavailable", n["error"].asText())
            assertEquals(0L, n["summary"]["scanned"].asLong())
            assertEquals(0L, count("credits"))
            assertEquals("pending", mapper.readTree(call("GET", "/payments/page-1").body())["state"].asText())
        } finally {
            jdbc.execute("DROP TRIGGER fail_second_credit ON credits")
            jdbc.execute("DROP FUNCTION fail_second_credit()")
        }
        assertSummary(call("POST", "/reconciliation-runs"), 3, 3, 0, 0)
    }

    @Test fun `empty statement is a complete zero run`() {
        assertSummary(call("POST", "/reconciliation-runs"), 0, 0, 0, 0)
        assertEquals(0L, count("credits"))
    }

    @Test fun `business exceptions in paginated statement are counted per run without duplicate history`() {
        register(); register("p-101")
        result(webhook(), 200, "credited")
        settle("cap-100", "p-100")
        settle("bad-amount", "p-101", amount=1251)
        settle("bad-currency", "p-101", currency="USD")
        settle("another-ref", "p-100")
        settle("unknown-ref", "missing")
        repeat(2) { assertSummary(call("POST", "/reconciliation-runs"), 5, 0, 1, 4) }
        assertEquals(4L, count("exceptions"))
        assertEquals(setOf("amount_mismatch", "currency_mismatch", "payment_ref_conflict", "unknown_payment"),
            mapper.readTree(call("GET", "/exceptions").body()).map { it["reason"].asText() }.toSet())
        assertEquals(1L, count("credits")); assertEquals(1250L, total())
    }

    @Test fun `malformed last observation prevents all writes from that page`() {
        seedThree()
        statementOverride = { query ->
            val (_, body) = forwardStatement(query)
            val n = mapper.readTree(body) as com.fasterxml.jackson.databind.node.ObjectNode
            (n["items"][1] as com.fasterxml.jackson.databind.node.ObjectNode).put("amount_minor", "1250")
            200 to mapper.writeValueAsString(n)
        }
        val response = call("POST", "/reconciliation-runs")
        assertEquals(503, response.statusCode(), response.body())
        val n = mapper.readTree(response.body())
        assertTrue(n["incomplete"].asBoolean())
        assertEquals("provider_invalid_page", n["error"].asText())
        assertEquals(0L, n["summary"]["scanned"].asLong())
        assertEquals(0L, count("credits"))
        statementOverride = null
        assertSummary(call("POST", "/reconciliation-runs"), 3, 3, 0, 0)
    }

    @ParameterizedTest
    @ValueSource(strings=["repeated_cursor", "regressed_cursor", "changed_snapshot", "regressed_seq", "missing_cursor", "fractional_amount", "bad_json", "premature_end"])
    fun `invalid second page stops without applying its observations`(fault: String) {
        seedThree()
        statementOverride = { query ->
            val (status, body) = forwardStatement(query)
            if (query.startsWith("after=0&")) status to body else {
                val n = mapper.readTree(body) as com.fasterxml.jackson.databind.node.ObjectNode
                when (fault) {
                    "repeated_cursor" -> n.put("next_after", 2)
                    "regressed_cursor" -> n.put("next_after", 1)
                    "changed_snapshot" -> n.put("snapshot_max", 4)
                    "regressed_seq" -> (n["items"][0] as com.fasterxml.jackson.databind.node.ObjectNode).put("seq", 2)
                    "missing_cursor" -> n.remove("next_after")
                    "fractional_amount" -> (n["items"][0] as com.fasterxml.jackson.databind.node.ObjectNode).put("amount_minor", 1250.5)
                    "premature_end" -> n.putArray("items")
                }
                200 to if (fault == "bad_json") "{" else mapper.writeValueAsString(n)
            }
        }
        val response = call("POST", "/reconciliation-runs")
        assertEquals(503, response.statusCode(), response.body())
        val n = mapper.readTree(response.body())
        assertEquals("provider_invalid_page", n["error"].asText())
        assertTrue(n["incomplete"].asBoolean())
        assertEquals(2L, n["summary"]["scanned"].asLong())
        assertEquals(2L, count("credits")); assertEquals(2500L, total())
        statementOverride = null
        assertSummary(call("POST", "/reconciliation-runs"), 3, 1, 2, 0)
    }

    @Test fun granularLocksAllowIndependentPaymentWhileConflictingWebhookWaits() {
        register("held"); register("independent")
        val held = Observation("held", "ref-held", 1250, "EUR")
        val executor = Executors.newFixedThreadPool(2)
        try {
            DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { connection ->
                connection.autoCommit = false
                try {
                    PaymentLocks.pageKeys(listOf(held)).forEach { key ->
                        connection.prepareStatement("SELECT pg_advisory_xact_lock(?)").use {
                            it.setLong(1, key); it.execute()
                        }
                    }
                    val conflicting = executor.submit<HttpResponse<String>> {
                        webhook("""{"event_id":"held-event","type":"payment.settled","provider_ref":"ref-held","payment_id":"held","amount_minor":1250,"currency":"EUR"}""")
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    var waiting = false
                    while (System.nanoTime() < deadline) {
                        waiting = jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted", Long::class.java)!! > 0
                        if (waiting) break
                        Thread.yield()
                    }
                    assertTrue(waiting, "PostgreSQL must report an actual advisory lock waiter")
                    val independent = executor.submit<HttpResponse<String>> {
                        webhook("""{"event_id":"independent-event","type":"payment.settled","provider_ref":"ref-independent","payment_id":"independent","amount_minor":1250,"currency":"EUR"}""")
                    }
                    result(independent.get(10, TimeUnit.SECONDS), 200, "credited")
                    assertFalse(conflicting.isDone, "Conflicting operation must still await held transaction")
                    assertEquals(1L, count("credits"))
                    connection.commit()
                    result(conflicting.get(10, TimeUnit.SECONDS), 200, "credited")
                } finally { connection.rollback() }
            }
            assertEquals(2L, count("credits")); assertEquals(2L, count("webhook_receipts"))
            assertEquals(2500L, total()); assertEquals(0L, count("exceptions"))
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS)) }
    }

    @Test fun overlappingPagesInReverseOrderDoNotDeadlockOrDoubleCredit() {
        register("page-a"); register("page-b")
        val a = Observation("page-a", "ref-a", 1250, "EUR")
        val b = Observation("page-b", "ref-b", 1250, "EUR")
        val barrier = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(listOf(a,b), listOf(b,a)).map { page -> executor.submit<List<String>> {
                barrier.await(10, TimeUnit.SECONDS); payments.reconcilePage(page)
            } }
            val results = futures.flatMap { it.get(20, TimeUnit.SECONDS) }
            assertEquals(2, results.count { it == "credited" })
            assertEquals(2, results.count { it == "already_credited" })
            assertEquals(2L, count("credits")); assertEquals(2500L, total())
            assertEquals(0L, count("webhook_receipts")); assertEquals(0L, count("exceptions"))
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM payments WHERE state='settled'", Long::class.java)!!)
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS)) }
    }

    @ParameterizedTest
    @ValueSource(strings=["event", "body", "payment", "ref"])
    fun conflictingIdentitiesAreSerializedAcrossConcurrentWebhooks(identity: String) {
        register("race-a"); register("race-b")
        fun event(id: String, payment: String, ref: String, amount: Long=1250) =
            """{"event_id":"$id","type":"payment.settled","provider_ref":"$ref","payment_id":"$payment","amount_minor":$amount,"currency":"EUR"}"""
        val first = event("evt-a", "race-a", "ref-a")
        val second = when(identity) {
            "event" -> event("evt-a", "race-b", "ref-b")
            "body" -> event("evt-a", "race-a", "ref-a", 1251)
            "payment" -> event("evt-b", "race-a", "ref-b")
            else -> event("evt-b", "race-b", "ref-a")
        }
        val barrier = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val replies = listOf(first,second).map { body -> executor.submit<HttpResponse<String>> {
                barrier.await(10,TimeUnit.SECONDS); webhook(body)
            } }.map { it.get(20,TimeUnit.SECONDS) }
            if (identity == "event") {
                assertSameEventWinner(listOf(first,second), replies, validBoth=true)
            } else if (identity == "body") {
                assertSameEventWinner(listOf(first,second), replies, validBoth=false)
            } else {
                replies.forEach { assertEquals(200,it.statusCode(),it.body()) }
                assertEquals(setOf("credited","exception"), replies.map { mapper.readTree(it.body())["result"].asText() }.toSet())
                assertEquals(2L,count("webhook_receipts")); assertEquals(1L,count("credits"))
                assertEquals(1250L,total()); assertEquals(1L,count("exceptions"))
            }
            assertEquals(count("credits"),jdbc.queryForObject("SELECT count(*) FROM payments WHERE state='settled'",Long::class.java)!!)
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS)) }
    }

    @ParameterizedTest
    @ValueSource(booleans=[false,true])
    fun bodyConflictChecksBothCommitOrders(invalidFirst: Boolean) {
        register("race-a"); register("race-b")
        fun body(amount: Long) = """{"event_id":"evt-a","type":"payment.settled","provider_ref":"ref-a","payment_id":"race-a","amount_minor":$amount,"currency":"EUR"}"""
        val bodies = if (invalidFirst) listOf(body(1251),body(1250)) else listOf(body(1250),body(1251))
        assertSameEventWinner(bodies, bodies.map { webhook(it) }, validBoth=false)
    }

    private fun assertSameEventWinner(bodies: List<String>, replies: List<HttpResponse<String>>, validBoth: Boolean) {
        assertEquals(listOf(200,409), replies.map { it.statusCode() }.sorted())
        val winnerIndex = replies.indexOfFirst { it.statusCode()==200 }
        val winner = mapper.readTree(bodies[winnerIndex])
        val loser = mapper.readTree(bodies[1-winnerIndex])
        val credited = if (validBoth) true else winner["amount_minor"].asLong()==1250L
        result(replies[winnerIndex],200,if (credited) "credited" else "exception")
        result(replies[1-winnerIndex],409,"event_conflict")
        val receipt = jdbc.queryForMap("SELECT result,business_body::text AS body FROM webhook_receipts WHERE event_id='evt-a'")
        assertEquals(1L,count("webhook_receipts"))
        assertEquals(if (credited) "credited" else "exception",receipt["result"])
        val observation = mapper.readTree(receipt["body"].toString())["observation"]
        for (field in listOf("payment_id","provider_ref","amount_minor","currency")) assertEquals(winner[field],observation[field],field)
        assertEquals("payment.settled",mapper.readTree(receipt["body"].toString())["type"].asText())
        // In the valid event-ID race zero credits is ALWAYS a failure, regardless of winner.
        assertEquals(if (credited) 1L else 0L,count("credits"))
        assertEquals(if (credited) 1250L else 0L,total())
        if (credited) {
            val credit=jdbc.queryForMap("SELECT payment_id,provider_ref,amount_minor,source FROM credits")
            assertEquals(winner["payment_id"].asText(),credit["payment_id"])
            assertEquals(winner["provider_ref"].asText(),credit["provider_ref"])
            assertEquals(1250L,credit["amount_minor"]); assertEquals("webhook",credit["source"])
        }
        val states=jdbc.queryForList("SELECT payment_id,state,amount_minor,currency FROM payments")
        assertEquals(2,states.size)
        states.forEach { row ->
            val expected=if (credited && row["payment_id"]==winner["payment_id"].asText()) "settled" else "pending"
            assertEquals(expected,row["state"],row.toString())
            assertEquals(1250L,row["amount_minor"]);assertEquals("EUR",row["currency"])
        }
        val diagnostics=jdbc.queryForList("SELECT reason,event_id,payment_id,provider_ref,amount_minor,currency FROM exceptions")
        assertEquals(if (credited) 1 else 2,diagnostics.size)
        val conflict=diagnostics.single { it["reason"]=="event_conflict" }
        fun assertObservation(row: Map<String,Any?>, observed: com.fasterxml.jackson.databind.JsonNode) {
            assertEquals("evt-a",row["event_id"])
            assertEquals(observed["payment_id"].asText(),row["payment_id"])
            assertEquals(observed["provider_ref"].asText(),row["provider_ref"])
            assertEquals(observed["amount_minor"].asLong(),row["amount_minor"])
            assertEquals("EUR",row["currency"])
        }
        assertObservation(conflict,loser)
        if (!credited) assertObservation(diagnostics.single { it["reason"]=="amount_mismatch" },winner)
    }

    @Test fun `provider keeps immutable settlements and stable statement snapshot`() {
        val body="""{"payment_id":"p-100","amount_minor":1250,"currency":"EUR"}"""
        val first=call("PUT","/demo/settlements/cap-100",body,targetPort=providerPort)
        assertEquals(201,first.statusCode())
        val again=call("PUT","/demo/settlements/cap-100",body,targetPort=providerPort)
        assertEquals(200,again.statusCode()); assertEquals(first.body(),again.body())
        assertEquals(409,call("PUT","/demo/settlements/cap-100",body.replace("1250","1251"),targetPort=providerPort).statusCode())
        val page=mapper.readTree(call("GET","/provider/settlements?after=0&limit=2",targetPort=providerPort).body())
        assertEquals(1,page["items"].size());assertTrue(page["next_after"].isNull)
        assertEquals(1L,page["snapshot_max"].asLong())
    }
}

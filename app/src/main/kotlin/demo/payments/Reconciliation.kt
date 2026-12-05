package demo.payments

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class RunSummary(
    val scanned: Long = 0,
    val credited: Long = 0,
    val alreadyCredited: Long = 0,
    val exceptions: Long = 0
) {
    fun withPage(results: List<String>) = RunSummary(
        scanned + results.size,
        credited + results.count { it == "credited" },
        alreadyCredited + results.count { it == "already_credited" },
        exceptions + results.count { it == "exception" }
    )
}

private class ProviderFailure(val code: String) : RuntimeException(code)
private data class StatementPage(val observations: List<Observation>, val snapshotMax: Long, val nextAfter: Long?)

@Service
class ReconciliationService(
    private val payments: PaymentService,
    private val mapper: ObjectMapper,
    @Value("\${demo.provider-base-url}") private val providerUrl: String,
    @Value("\${demo.reconciliation-page-size}") private val pageSize: Int
) {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    init {
        require(pageSize in 1..100) { "Reconciliation page size must be in 1..100" }
        require(URI.create(providerUrl).scheme in setOf("http", "https")) { "Provider URL must use HTTP(S)" }
    }

    // No transaction spans HTTP requests. Each validated page commits independently;
    // counters advance only after the proxied PaymentService transaction has committed.
    fun run(): ResponseEntity<Any> {
        var summary = RunSummary()
        var after = 0L
        var snapshot: Long? = null
        try {
            while (true) {
                val page = fetch(after, snapshot)
                val results = payments.reconcilePage(page.observations)
                summary = summary.withPage(results)
                snapshot = page.snapshotMax
                after = page.nextAfter ?: return ResponseEntity.ok(summary)
            }
        } catch (e: ProviderFailure) {
            return incomplete(e.code, summary)
        } catch (e: DataAccessException) {
            return incomplete("database_unavailable", summary)
        } catch (e: TransactionException) {
            return incomplete("database_unavailable", summary)
        }
    }

    private fun incomplete(reason: String, summary: RunSummary): ResponseEntity<Any> =
        ResponseEntity.status(503).body(mapOf("error" to reason, "incomplete" to true, "summary" to summary))

    private fun fetch(after: Long, snapshot: Long?): StatementPage {
        val query = "after=$after&limit=$pageSize" + (snapshot?.let { "&snapshot_max=$it" } ?: "")
        val request = HttpRequest.newBuilder(URI.create("${providerUrl.trimEnd('/')}/provider/settlements?$query"))
            .timeout(Duration.ofSeconds(5)).GET().build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        } catch (e: IOException) {
            throw ProviderFailure("provider_unavailable")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProviderFailure("provider_unavailable")
        }
        if (response.statusCode() != 200) throw ProviderFailure("provider_unavailable")
        // Validate the entire page before starting its database transaction.
        try {
            return parsePage(mapper.parse(response.body()), after, snapshot)
        } catch (e: ApiFailure) {
            throw ProviderFailure("provider_invalid_page")
        }
    }

    private fun parsePage(n: JsonNode, after: Long, snapshot: Long?): StatementPage {
        fun integer(node: JsonNode?): Long = node?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue() ?: invalid()
        val max = integer(n["snapshot_max"])
        if (max < after || (snapshot != null && max != snapshot)) invalid()
        val items = n["items"]?.takeIf { it.isArray && it.size() <= pageSize } ?: invalid()
        var last = after
        val observations = items.map { item ->
            if (!item.isObject) invalid()
            val seq = integer(item["seq"])
            if (seq <= last || seq > max) invalid()
            last = seq
            Observation(validId(item.textField("payment_id")), validId(item.textField("provider_ref")), item.amount(), item.currency())
        }
        val cursor = n["next_after"] ?: invalid()
        val next = if (cursor.isNull) null else integer(cursor)
        if (next != null) {
            if (observations.isEmpty() || next != last || next <= after || next >= max) invalid()
        } else if (last != max) {
            // A terminal page must reach the maximum captured on page one.
            invalid()
        }
        return StatementPage(observations, max, next)
    }
}

@RestController
class ReconciliationController(private val reconciliation: ReconciliationService) {
    @PostMapping("/reconciliation-runs")
    fun run(): ResponseEntity<Any> = reconciliation.run()
}

package demo.provider
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import org.springframework.http.HttpStatus
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
@RestController
class ProviderController(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper,
    private val settlements: ProviderSettlementService,
    @Value("\${demo.signing-key}") private val key: String,
    @Value("\${demo.webhook-url}") private val webhookUrl: String) {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private fun invalid(): Nothing = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY)
    private fun id(value: String): String = value.takeIf { it.isNotBlank() && it.codePointCount(0,it.length) <= 64 } ?: invalid()
    private fun text(n: JsonNode, field: String) = n[field]?.takeIf { it.isTextual }?.asText() ?: invalid()
    @PutMapping("/demo/settlements/{ref}")
    fun put(@PathVariable ref: String, @RequestBody n: JsonNode): ResponseEntity<Any> {
        id(ref)
        val paymentId = id(text(n,"payment_id"))
        val amount = n["amount_minor"]?.takeIf { it.isIntegralNumber && it.canConvertToLong() && it.longValue() in 1..1_000_000_000L }?.longValue() ?: invalid()
        val currency = text(n,"currency").takeIf { it.matches(Regex("[A-Z]{3}")) } ?: invalid()
        val (created, row) = settlements.put(ref, paymentId, amount, currency)
        return ResponseEntity.status(if (created) 201 else 200).body(row)
    }
    private fun settlement(ref: String) = jdbc.queryForList("SELECT seq,provider_ref,payment_id,amount_minor,currency FROM settlements WHERE provider_ref=?",ref).firstOrNull()
        ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    @PostMapping("/demo/settlements/{ref}/deliver")
    fun deliver(@PathVariable ref: String, @RequestBody n: JsonNode): ResponseEntity<String> {
        val row = settlement(id(ref))
        val payload = linkedMapOf("event_id" to id(text(n,"event_id")), "type" to "payment.settled",
            "provider_ref" to row["provider_ref"], "payment_id" to row["payment_id"], "amount_minor" to row["amount_minor"], "currency" to row["currency"])
        val bytes = mapper.writeValueAsBytes(payload)
        val signer = Mac.getInstance("HmacSHA256")
        signer.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8),"HmacSHA256"))
        val signature = signer.doFinal(bytes).joinToString("") { "%02x".format(it) }
        val response = try {
            client.send(HttpRequest.newBuilder(URI.create(webhookUrl)).timeout(Duration.ofSeconds(10))
                .header("Content-Type","application/json").header("X-Demo-Signature",signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) { throw ResponseStatusException(HttpStatus.BAD_GATEWAY,"webhook_delivery_failed",e) }
        return ResponseEntity.status(response.statusCode()).header("Content-Type","application/json").body(response.body())
    }
    @GetMapping("/provider/settlements")
    fun list(@RequestParam(defaultValue="0") after: Long, @RequestParam(defaultValue="2") limit: Int,
        @RequestParam(name="snapshot_max",required=false) snapshotMax: Long?): Map<String, Any?> {
        if (after < 0 || limit !in 1..100 || (snapshotMax != null && snapshotMax < after)) invalid()
        val max = snapshotMax ?: jdbc.queryForObject("SELECT COALESCE(MAX(seq),0) FROM settlements",Long::class.java)!!
        val items = jdbc.queryForList("SELECT seq,provider_ref,payment_id,amount_minor,currency FROM settlements WHERE seq>? AND seq<=? ORDER BY seq LIMIT ?",after,max,limit)
        val last = items.lastOrNull()?.get("seq") as Long?
        val more = last != null && jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM settlements WHERE seq>? AND seq<=?)",Boolean::class.java,last,max) == true
        return mapOf("items" to items,"snapshot_max" to max,"next_after" to if (more) last else null)
    }
}

@Service
class ProviderSettlementService(private val jdbc: JdbcTemplate) {
    @Transactional
    fun put(ref: String, paymentId: String, amount: Long, currency: String): Pair<Boolean, Map<String, Any?>> {
        // Allocate sequences in commit order. Otherwise a slow lower seq could commit
        // after snapshot_max was captured and appear midway through that snapshot.
        jdbc.execute("SELECT pg_advisory_xact_lock(5632001)")
        val created = jdbc.update("INSERT INTO settlements(provider_ref,payment_id,amount_minor,currency) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
            ref, paymentId, amount, currency) == 1
        val row = jdbc.queryForMap("SELECT seq,provider_ref,payment_id,amount_minor,currency FROM settlements WHERE provider_ref=?", ref)
        if (row["payment_id"] != paymentId || row["amount_minor"] != amount || row["currency"] != currency)
            throw ResponseStatusException(HttpStatus.CONFLICT, "immutable_settlement")
        return created to row
    }
}

package demo.payments
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
@Service
class PaymentService(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper) {
    @Transactional
    fun register(id: String, amount: Long, currency: String): Pair<Boolean, Map<String, Any?>> {
        val created = jdbc.update("INSERT INTO payments(payment_id,amount_minor,currency) VALUES (?,?,?) ON CONFLICT DO NOTHING", id, amount, currency) == 1
        val current = payment(id)
        if (current["amount_minor"] != amount || current["currency"] != currency)
            throw ApiFailure(HttpStatus.CONFLICT, "payment_conflict")
        return created to current
    }
    fun payment(id: String): Map<String, Any?> {
        val rows = jdbc.queryForList("""SELECT p.payment_id,p.amount_minor,p.currency,p.state,
            c.amount_minor AS credited_amount,c.source,c.provider_ref
            FROM payments p LEFT JOIN credits c ON c.payment_id=p.payment_id WHERE p.payment_id=?""",id)
        val row = rows.firstOrNull() ?: throw ApiFailure(HttpStatus.NOT_FOUND, "payment_not_found")
        return mapOf("payment_id" to row["payment_id"],"amount_minor" to row["amount_minor"],
            "currency" to row["currency"],"state" to row["state"],"credit" to
            if (row["provider_ref"] == null) null else mapOf("amount_minor" to row["credited_amount"],
                "source" to row["source"],"provider_ref" to row["provider_ref"]))
    }
    @Transactional
    fun webhook(event: Event): String {
        // All settlement writers take this transaction-scoped lock, including reconciliation.
        // Deliberate serialization for a small demo, across app instances. SQL uniqueness is final.
        // Do not read after catching a unique violation: PostgreSQL would abort that transaction.
        jdbc.execute("SELECT pg_advisory_xact_lock(5631001)")
        val body = mapper.writeValueAsString(mapOf("type" to event.type, "observation" to event.observation))
        val previous = jdbc.queryForList("SELECT business_body = ?::jsonb AS same FROM webhook_receipts WHERE event_id=?", body, event.eventId).firstOrNull()
        if (previous != null) {
            if (previous["same"] == true) return "duplicate"
            recordException("event_conflict", event.observation, event.eventId)
            // Normal return lets the diagnostic commit before HTTP 409.
            return "event_conflict"
        }
        val result = credit(event.observation, "webhook", event.eventId)
        jdbc.update("INSERT INTO webhook_receipts(event_id,business_body,result) VALUES (?,?::jsonb,?)", event.eventId, body, result)
        return result
    }
    @Transactional
    fun reconcilePage(observations: List<Observation>): List<String> {
        jdbc.execute("SELECT pg_advisory_xact_lock(5631001)")
        return observations.map { credit(it, "reconciliation", null) }
    }
    private fun credit(o: Observation, source: String, eventId: String?): String {
        val p = jdbc.queryForList("SELECT amount_minor,currency FROM payments WHERE payment_id=?", o.paymentId).firstOrNull()
        val existing = jdbc.queryForList("SELECT payment_id,provider_ref,amount_minor FROM credits WHERE payment_id=? OR provider_ref=?", o.paymentId, o.providerRef)
        val reason = when {
            p == null -> "unknown_payment"
            p["amount_minor"] != o.amountMinor -> "amount_mismatch"
            p["currency"] != o.currency -> "currency_mismatch"
            existing.any { it["provider_ref"] == o.providerRef && it["payment_id"] != o.paymentId } -> "provider_ref_conflict"
            existing.any { it["payment_id"] == o.paymentId && it["provider_ref"] != o.providerRef } -> "payment_ref_conflict"
            else -> null
        }
        if (reason != null) { recordException(reason, o, eventId); return "exception" }
        if (existing.isNotEmpty()) return "already_credited"
        jdbc.update("INSERT INTO credits(payment_id,provider_ref,amount_minor,source) VALUES (?,?,?,?)", o.paymentId,o.providerRef,o.amountMinor,source)
        jdbc.update("UPDATE payments SET state='settled' WHERE payment_id=?", o.paymentId)
        return "credited"
    }
    private fun recordException(reason: String, o: Observation, eventId: String?) {
        val identity = mapper.writeValueAsBytes(listOf(reason, o, if (reason == "event_conflict") eventId else null))
        val key = MessageDigest.getInstance("SHA-256").digest(identity).joinToString("") { "%02x".format(it) }
        jdbc.update("""INSERT INTO exceptions(observation_key,reason,payment_id,provider_ref,event_id,amount_minor,currency)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",key,reason,o.paymentId,o.providerRef,eventId,o.amountMinor,o.currency)
    }
    fun exceptions(): List<Map<String, Any?>> = jdbc.queryForList("SELECT reason,payment_id,provider_ref,event_id,amount_minor,currency FROM exceptions ORDER BY created_at,observation_key")
}

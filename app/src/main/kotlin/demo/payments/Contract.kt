package demo.payments
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpStatus
class ApiFailure(val status: HttpStatus, val code: String) : RuntimeException(code)
fun invalid(): Nothing = throw ApiFailure(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_structure")
fun validId(value: String): String = value.takeIf { it.isNotBlank() && it.codePointCount(0,it.length) <= 64 } ?: invalid()
fun JsonNode.textField(name: String): String = get(name)?.takeIf { it.isTextual }?.asText() ?: invalid()
fun JsonNode.amount(): Long = get("amount_minor")?.takeIf {
    it.isIntegralNumber && it.canConvertToLong() && it.longValue() in 1..1_000_000_000L
}?.longValue() ?: invalid()
fun JsonNode.currency(): String = textField("currency").takeIf { it.matches(Regex("[A-Z]{3}")) } ?: invalid()
fun ObjectMapper.parse(bytes: ByteArray): JsonNode = try {
    readTree(bytes)?.takeIf { it.isObject } ?: invalid()
} catch (e: com.fasterxml.jackson.core.JsonProcessingException) { invalid() }
data class Observation(val paymentId: String, val providerRef: String, val amountMinor: Long, val currency: String)
data class Event(val eventId: String, val type: String, val observation: Observation) {
    companion object {
        fun parse(n: JsonNode): Event {
            val type = n.textField("type").takeIf { it == "payment.settled" } ?: invalid()
            return Event(validId(n.textField("event_id")), type, Observation(
                validId(n.textField("payment_id")), validId(n.textField("provider_ref")), n.amount(), n.currency()))
        }
    }
}

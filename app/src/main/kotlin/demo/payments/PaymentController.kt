package demo.payments
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.MessageDigest
@RestController
class PaymentController(private val service: PaymentService, private val mapper: ObjectMapper,
    @Value("\${demo.signing-key}") private val signingKey: String) {
    @PutMapping("/payments/{id}")
    fun register(@PathVariable id: String, @RequestBody body: ByteArray): ResponseEntity<Any> {
        validId(id)
        val n = mapper.parse(body)
        val amount = n.amount()
        val currency = n.currency().takeIf { it == "EUR" } ?: invalid()
        val (created, payment) = service.register(id, amount, currency)
        return ResponseEntity.status(if (created) 201 else 200).body(payment)
    }
    @GetMapping("/payments/{id}")
    fun get(@PathVariable id: String) = service.payment(validId(id))
    @PostMapping("/webhooks/provider")
    fun webhook(@RequestHeader("X-Demo-Signature", required=false) signature: String?, @RequestBody(required=false) body: ByteArray?): ResponseEntity<Any> {
        val bytes = body ?: byteArrayOf()
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(signingKey.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
        val expected = mac.doFinal(bytes)
        val supplied = signature?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            ?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray() ?: ByteArray(32)
        if (!MessageDigest.isEqual(expected, supplied) || signature == null || !signature.matches(Regex("[0-9a-f]{64}")))
            throw ApiFailure(HttpStatus.UNAUTHORIZED, "invalid_signature")
        val result = service.webhook(Event.parse(mapper.parse(bytes)))
        return ResponseEntity.status(if (result == "event_conflict") 409 else 200).body(mapOf("result" to result))
    }
    @GetMapping("/exceptions")
    fun exceptions() = service.exceptions()
}
@RestControllerAdvice
class Errors {
    @ExceptionHandler(ApiFailure::class)
    fun api(e: ApiFailure) = ResponseEntity.status(e.status).body(mapOf("error" to e.code))
    @ExceptionHandler(DataAccessException::class, org.springframework.transaction.TransactionException::class)
    fun database() = ResponseEntity.status(503).body(mapOf("error" to "database_unavailable"))
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException::class)
    fun unreadable() = ResponseEntity.unprocessableEntity().body(mapOf("error" to "invalid_structure"))
}

package demo.payments

import org.springframework.jdbc.core.JdbcTemplate
import java.nio.ByteBuffer
import java.security.MessageDigest

/** PostgreSQL transaction locks shared by every settlement writer across JVMs. */
object PaymentLocks {
    private fun key(namespace: Long, id: String): Long {
        val hash = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))).long
        return (namespace shl 60) or (hash and 0x0fffffffffffffffL)
    }

    fun webhookKeys(event: Event): List<Long> =
        (pageKeys(listOf(event.observation)) + key(1, event.eventId)).distinct().sorted()

    fun pageKeys(observations: List<Observation>): List<Long> = observations.flatMap {
        listOf(key(2, it.paymentId), key(3, it.providerRef))
    }.distinct().sorted()

    fun acquire(jdbc: JdbcTemplate, keys: List<Long>) {
        // All keys for the transaction, including the entire page, precede any writes.
        // Hash collisions cause extra waiting, never weaker protection. Never mix
        // this protocol with the former global lock on the same database.
        keys.distinct().sorted().forEach { key ->
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", { _, _ -> Unit }, key)
        }
    }
}

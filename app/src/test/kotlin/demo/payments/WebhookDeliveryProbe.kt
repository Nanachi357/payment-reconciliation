package demo.payments

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.web.filter.OncePerRequestFilter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Counts actual arrivals at the application, rather than just calls to a client library. */
class WebhookDeliveryProbe : OncePerRequestFilter() {
    private val arrivals = ConcurrentHashMap<String, AtomicInteger>()

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.method == "POST" && request.requestURI == "/webhooks/provider") {
            request.getHeader("X-Test-Delivery")?.let { tag ->
                arrivals.computeIfAbsent(tag) { AtomicInteger() }.incrementAndGet()
            }
        }
        chain.doFilter(request, response)
    }

    fun count(tag: String): Int = arrivals[tag]?.get() ?: 0
}

@TestConfiguration(proxyBeanMethods = false)
class WebhookDeliveryTestConfiguration {
    @Bean fun webhookDeliveryProbe() = WebhookDeliveryProbe()
}

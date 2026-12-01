package com.deepak.api.gateway;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitGlobalFilterTests {

    @Test
    void allowsOneHundredRequestsThenReturnsTooManyRequestsForSameIp() {
        RateLimitGlobalFilter filter = new RateLimitGlobalFilter(100, 300000);
        AtomicInteger forwardedRequests = new AtomicInteger();
        GatewayFilterChain chain = exchange -> {
            forwardedRequests.incrementAndGet();
            return Mono.empty();
        };

        for (int request = 0; request < 100; request++) {
            MockServerWebExchange exchange = exchangeFrom("192.0.2.1", 10000 + request);
            filter.filter(exchange, chain).block();
        }

        MockServerWebExchange limitedExchange = exchangeFrom("192.0.2.1", 20000);
        filter.filter(limitedExchange, chain).block();

        assertEquals(100, forwardedRequests.get());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, limitedExchange.getResponse().getStatusCode());
        assertEquals("100", limitedExchange.getResponse().getHeaders().getFirst("X-RateLimit-Limit"));
        assertEquals("0", limitedExchange.getResponse().getHeaders().getFirst("X-RateLimit-Remaining"));
        long retryAfter = Long.parseLong(limitedExchange.getResponse().getHeaders().getFirst("Retry-After"));
        assertTrue(retryAfter > 0);
    }

    @Test
    void countsDifferentIpsSeparately() {
        RateLimitGlobalFilter filter = new RateLimitGlobalFilter(1, 300000);
        AtomicInteger forwardedRequests = new AtomicInteger();
        GatewayFilterChain chain = exchange -> {
            forwardedRequests.incrementAndGet();
            return Mono.empty();
        };

        MockServerWebExchange firstClient = exchangeFrom("192.0.2.1", 10000);
        filter.filter(firstClient, chain).block();
        MockServerWebExchange secondClient = exchangeFrom("192.0.2.2", 10000);
        filter.filter(secondClient, chain).block();

        assertEquals(2, forwardedRequests.get());
    }

    private MockServerWebExchange exchangeFrom(String ip, int port) {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress(ip, port))
                .build());
    }
}

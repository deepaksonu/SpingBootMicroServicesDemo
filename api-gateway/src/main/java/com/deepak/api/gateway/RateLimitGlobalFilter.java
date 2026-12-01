package com.deepak.api.gateway;

import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

@Component
public class RateLimitGlobalFilter implements GlobalFilter, Ordered {

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final int maxRequests;
    private final long windowNanos;

    public RateLimitGlobalFilter(
            @Value("${rate-limit.max-requests:100}") int maxRequests,
            @Value("${rate-limit.window-millis:300000}") long windowMillis) {
        if (maxRequests <= 0 || windowMillis <= 0) {
            throw new IllegalArgumentException("Rate limit and window must be positive");
        }
        this.maxRequests = maxRequests;
        this.windowNanos = TimeUnit.MILLISECONDS.toNanos(windowMillis);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        InetSocketAddress remoteAddress = exchange.getRequest().getRemoteAddress();
        if (remoteAddress == null) {
            exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            return exchange.getResponse().setComplete();
        }

        String clientIp = remoteAddress.getAddress() == null
                ? remoteAddress.getHostString()
                : remoteAddress.getAddress().getHostAddress();
        AtomicReference<Decision> decision = new AtomicReference<>();
        buckets.compute(clientIp, (key, bucket) -> {
            Bucket currentBucket = bucket == null ? new Bucket() : bucket;
            decision.set(currentBucket.check(System.nanoTime(), maxRequests, windowNanos));
            return currentBucket;
        });

        Decision result = decision.get();
        exchange.getResponse().getHeaders().set("X-RateLimit-Limit", String.valueOf(maxRequests));
        exchange.getResponse().getHeaders().set("X-RateLimit-Remaining", String.valueOf(result.remaining));
        if (!result.allowed) {
            exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
            exchange.getResponse().getHeaders().set("Retry-After", String.valueOf(result.retryAfterSeconds));
            return exchange.getResponse().setComplete();
        }
        return chain.filter(exchange);
    }

    @Scheduled(fixedDelay = 60000)
    public void removeExpiredBuckets() {
        buckets.forEach((clientIp, bucket) -> buckets.computeIfPresent(clientIp,
                (key, currentBucket) -> currentBucket.isIdle(System.nanoTime(), windowNanos) ? null : currentBucket));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    private static final class Bucket {
        private final Deque<Long> requestTimes = new ArrayDeque<>();
        private long lastSeenNanos;

        private Decision check(long now, int maxRequests, long windowNanos) {
            lastSeenNanos = now;
            while (!requestTimes.isEmpty() && now - requestTimes.peekFirst() >= windowNanos) {
                requestTimes.removeFirst();
            }
            if (requestTimes.size() >= maxRequests) {
                long waitNanos = windowNanos - (now - requestTimes.peekFirst());
                long retryAfterSeconds = Math.max(1, (waitNanos + TimeUnit.SECONDS.toNanos(1) - 1)
                        / TimeUnit.SECONDS.toNanos(1));
                return new Decision(false, 0, retryAfterSeconds);
            }
            requestTimes.addLast(now);
            return new Decision(true, maxRequests - requestTimes.size(), 0);
        }

        private boolean isIdle(long now, long windowNanos) {
            return now - lastSeenNanos >= windowNanos;
        }
    }

    private static final class Decision {
        private final boolean allowed;
        private final int remaining;
        private final long retryAfterSeconds;

        private Decision(boolean allowed, int remaining, long retryAfterSeconds) {
            this.allowed = allowed;
            this.remaining = remaining;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }
}

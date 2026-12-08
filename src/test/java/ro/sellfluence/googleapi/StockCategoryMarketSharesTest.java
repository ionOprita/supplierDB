package ro.sellfluence.googleapi;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockCategoryMarketSharesTest {
    @Test
    void failuresRetryAfterOneMinuteAndKeepTheLastGoodPercentages() {
        var first = Map.of("2027-01", new BigDecimal("0.12"));
        var next = Map.of("2027-01", BigDecimal.ZERO);
        var time = new AtomicReference<>(Instant.EPOCH);
        var calls = new AtomicInteger();
        var cache = new StockCategoryMarketShares((book, tab) -> switch (calls.incrementAndGet()) {
            case 1, 3 -> throw new IOException("Sheets unavailable");
            case 2 -> first;
            default -> next;
        }, time::get);

        assertTrue(cache.lookup("S", 9).isEmpty());
        time.updateAndGet(t -> t.plusSeconds(59));
        assertTrue(cache.lookup("S", 9).isEmpty());
        assertEquals(1, calls.get());
        time.updateAndGet(t -> t.plusSeconds(1));
        assertEquals(first, cache.lookup("S", 9));
        time.updateAndGet(t -> t.plus(Duration.ofHours(1)).minusSeconds(1));
        assertEquals(first, cache.lookup("S", 9));
        assertEquals(2, calls.get());
        time.updateAndGet(t -> t.plusSeconds(1));
        assertEquals(first, cache.lookup("S", 9));
        assertEquals(3, calls.get());
        time.updateAndGet(t -> t.plusSeconds(59));
        assertEquals(first, cache.lookup("S", 9));
        time.updateAndGet(t -> t.plusSeconds(1));
        assertEquals(next, cache.lookup("S", 9));
        assertEquals(4, calls.get());
    }

    @Test
    void simultaneousRequestsShareOneReadAndOtherWorkbookTabsCanLoadIndependently() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var cache = new StockCategoryMarketShares((book, tab) -> {
            calls.incrementAndGet();
            if (book.equals("S") && tab == 9) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for release");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            return Map.of("2027-01", BigDecimal.valueOf(tab));
        }, () -> Instant.EPOCH);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> cache.lookup("S", 9));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var second = pool.submit(() -> cache.lookup("S", 9));
                assertEquals(Map.of("2027-01", BigDecimal.TEN),
                        pool.submit(() -> cache.lookup("S", 10)).get(5, TimeUnit.SECONDS));
                assertEquals(Map.of("2027-01", BigDecimal.valueOf(9)),
                        pool.submit(() -> cache.lookup("K", 9)).get(5, TimeUnit.SECONDS));
                release.countDown();
                var result = Map.of("2027-01", BigDecimal.valueOf(9));
                assertEquals(result, first.get(5, TimeUnit.SECONDS));
                assertEquals(result, second.get(5, TimeUnit.SECONDS));
                assertEquals(3, calls.get());
            } finally {
                release.countDown();
            }
        }
    }
}

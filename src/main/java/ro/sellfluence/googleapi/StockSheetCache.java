package ro.sellfluence.googleapi;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Shares one worksheet read per key and serves the last good value on transient Google errors. */
final class StockSheetCache<K, V> {
    private static final Logger LOG = Logger.getLogger(StockSheetCache.class.getName());
    private static final Duration CACHE_TIME = Duration.ofHours(1);
    private static final Duration RETRY_DELAY = Duration.ofMinutes(1);

    @FunctionalInterface
    interface Reader<K, V> {
        V read(K key) throws IOException;
    }

    private final class Entry {
        private V value = empty;
        private Instant refreshAt = Instant.MIN;
    }

    private final ConcurrentHashMap<K, Entry> entries = new ConcurrentHashMap<>();
    private final Reader<K, V> reader;
    private final Supplier<Instant> now;
    private final V empty;
    private final String readFailure;

    StockSheetCache(Reader<K, V> reader, Supplier<Instant> now, V empty, String readFailure) {
        this.reader = reader;
        this.now = now;
        this.empty = empty;
        this.readFailure = readFailure;
    }

    V get(K key) {
        var entry = entries.computeIfAbsent(key, _ -> new Entry());
        synchronized (entry) {
            if (!now.get().isBefore(entry.refreshAt)) {
                try {
                    entry.value = reader.read(key);
                    entry.refreshAt = now.get().plus(CACHE_TIME);
                } catch (IOException | RuntimeException e) {
                    entry.refreshAt = now.get().plus(RETRY_DELAY);
                    LOG.log(Level.WARNING, readFailure, e);
                }
            }
            return entry.value;
        }
    }
}

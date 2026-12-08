package ro.sellfluence.googleapi;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Reads worksheet percentages for snapshots that predate the market-share field. */
public final class StockCategoryMarketShares {
    private static final Logger LOG = Logger.getLogger(StockCategoryMarketShares.class.getName());
    private static final Duration CACHE_TIME = Duration.ofHours(1);
    private static final Duration RETRY_DELAY = Duration.ofMinutes(1);
    private static final StockCategoryMarketShares CACHE =
            new StockCategoryMarketShares(StockCategorySheetReader::readMarketShares, Instant::now);

    @FunctionalInterface
    interface Reader {
        Map<String, BigDecimal> read(String spreadsheetId, int sheetId) throws IOException;
    }

    private record Tab(String spreadsheetId, int sheetId) {}
    private static final class Entry {
        private Map<String, BigDecimal> values = Map.of();
        private Instant refreshAt = Instant.MIN;
    }

    private final ConcurrentHashMap<Tab, Entry> entries = new ConcurrentHashMap<>();
    private final Reader reader;
    private final Supplier<Instant> now;

    StockCategoryMarketShares(Reader reader, Supplier<Instant> now) {
        this.reader = reader;
        this.now = now;
    }

    public static Map<String, BigDecimal> get(String spreadsheetId, int sheetId) {
        return CACHE.lookup(spreadsheetId, sheetId);
    }

    Map<String, BigDecimal> lookup(String spreadsheetId, int sheetId) {
        if (spreadsheetId == null || spreadsheetId.isBlank() || sheetId < 0) return Map.of();
        var entry = entries.computeIfAbsent(new Tab(spreadsheetId, sheetId), _ -> new Entry());
        synchronized (entry) {
            if (!now.get().isBefore(entry.refreshAt)) {
                try {
                    entry.values = Map.copyOf(reader.read(spreadsheetId, sheetId));
                    entry.refreshAt = now.get().plus(CACHE_TIME);
                } catch (IOException | RuntimeException e) {
                    entry.refreshAt = now.get().plus(RETRY_DELAY);
                    LOG.log(Level.WARNING, "Could not read market shares for stock category tab " + sheetId, e);
                }
            }
            return entry.values;
        }
    }
}

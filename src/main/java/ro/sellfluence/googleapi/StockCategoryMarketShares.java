package ro.sellfluence.googleapi;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

/** Reads worksheet percentages for snapshots that predate the market-share field. */
public final class StockCategoryMarketShares {
    private static final StockCategoryMarketShares CACHE =
            new StockCategoryMarketShares(StockCategorySheetReader::readMarketShares, Instant::now);

    @FunctionalInterface
    interface Reader {
        Map<String, BigDecimal> read(String spreadsheetId, int sheetId) throws IOException;
    }

    private record Tab(String spreadsheetId, int sheetId) {}
    private final StockSheetCache<Tab, Map<String, BigDecimal>> entries;

    StockCategoryMarketShares(Reader reader, Supplier<Instant> now) {
        entries = new StockSheetCache<>(tab -> Map.copyOf(reader.read(tab.spreadsheetId(), tab.sheetId())),
                now, Map.of(), "Could not read stock category market shares");
    }

    public static Map<String, BigDecimal> get(String spreadsheetId, int sheetId) {
        return CACHE.lookup(spreadsheetId, sheetId);
    }

    Map<String, BigDecimal> lookup(String spreadsheetId, int sheetId) {
        if (spreadsheetId == null || spreadsheetId.isBlank() || sheetId < 0) return Map.of();
        return entries.get(new Tab(spreadsheetId, sheetId));
    }
}

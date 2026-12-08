package ro.sellfluence.googleapi;

import ro.sellfluence.db.StockCategoryReport.TransportSettings;

import java.time.Instant;
import java.util.function.Supplier;

/** Reads the Setari tab for stock snapshots captured before transport settings were included. */
public final class StockTransportSettings {
    // S. Stocuri, Setari!B20:C26, captured 2026-12-08 for installations with an older snapshot.
    private static final String S_WORKBOOK_ID = "1fNOYIx057225mG-jo71a7U1CD95b7cqDVPScvsHT0ng";
    private static final TransportSettings S_CAPTURE = new TransportSettings(3, 6, 12, 42, 90);
    private static final StockTransportSettings CACHE =
            new StockTransportSettings(StockCategorySheetReader::readTransportSettings, Instant::now);

    private final StockSheetCache<String, TransportSettings> entries;

    StockTransportSettings(StockSheetCache.Reader<String, TransportSettings> reader, Supplier<Instant> now) {
        entries = new StockSheetCache<>(reader, now, null, "Could not read stock transport settings");
    }

    public static TransportSettings get(String spreadsheetId) {
        return CACHE.lookup(spreadsheetId);
    }

    TransportSettings lookup(String spreadsheetId) {
        if (spreadsheetId == null || spreadsheetId.isBlank()) return TransportSettings.EMPTY;
        var latest = entries.get(spreadsheetId);
        if (latest != null) return latest;
        return S_WORKBOOK_ID.equals(spreadsheetId) ? S_CAPTURE : TransportSettings.EMPTY;
    }
}

package ro.sellfluence.googleapi;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StockTransportSettingsTest {
    @Test
    void offlineCaptureIsSpecificToItsWorkbookAndYieldsToTheNextSuccessfulRead() {
        var verifiedId = "1fNOYIx057225mG-jo71a7U1CD95b7cqDVPScvsHT0ng";
        var time = new AtomicReference<>(Instant.EPOCH);
        var cache = new StockTransportSettings(id -> {
            if (time.get().equals(Instant.EPOCH)) throw new IOException("Sheets unavailable");
            return TransportSettings.EMPTY; // The workbook owner cleared the settings.
        }, time::get);
        assertEquals(new TransportSettings(3, 6, 12, 42, 90), cache.lookup(verifiedId));
        assertEquals(TransportSettings.EMPTY, cache.lookup("different-workbook"));
        time.updateAndGet(t -> t.plus(Duration.ofMinutes(1)));
        assertEquals(TransportSettings.EMPTY, cache.lookup(verifiedId));
    }

    @Test
    void cachesPerWorkbookAndRetainsLastKnownSettingsUntilSheetsCanBeReadAgain() {
        var first = new TransportSettings(3, 6, 12, 42, 90);
        var other = new TransportSettings(2, 4, 10, 25, 55);
        var calls = new AtomicInteger();
        var time = new AtomicReference<>(Instant.EPOCH);
        var cache = new StockTransportSettings(id -> {
            if (calls.incrementAndGet() == 3) throw new IOException("Sheets unavailable");
            return "S".equals(id) ? first : other;
        }, time::get);
        assertEquals(TransportSettings.EMPTY, cache.lookup(null));
        assertEquals(TransportSettings.EMPTY, cache.lookup(" "));
        assertEquals(first, cache.lookup("S"));
        assertEquals(first, cache.lookup("S"));
        assertEquals(other, cache.lookup("K"));
        assertEquals(2, calls.get());
        time.updateAndGet(t -> t.plus(Duration.ofHours(1)));
        assertEquals(first, cache.lookup("S"));
        assertEquals(first, cache.lookup("S"));
        assertEquals(3, calls.get());
        time.updateAndGet(t -> t.plus(Duration.ofMinutes(1)));
        assertEquals(first, cache.lookup("S"));
        assertEquals(4, calls.get());
    }
}

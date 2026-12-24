package ro.sellfluence.emagapi;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class FetchProductOffersTest {
    private static final UUID VENDOR = UUID.randomUUID();
    private static final List<CampaignRating> RATINGS = List.of(new CampaignRating(42, "PNK", 100, 2));
    private static final List<ProductOfferPage> PAGES = List.of(
            ProductOfferPage.parse(1, """
                    {"isError":false,"results":[{"id":42,"part_number_key":"PNK","status":1,"future_property":{"value":5}}]}
                    """),
            ProductOfferPage.parse(2, """
                    {"isError":false,"results":[]}
                    """));

    @Test
    void storesAllPagesWithTheBucharestDateAtCompletion() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-09-24T20:59:59Z"));
        var completion = Instant.parse("2026-09-24T21:00:01Z");
        Runnable checkpoint = () -> {};
        var count = FetchProductOffers.collect(VENDOR, now::get, check -> {
            assertSame(checkpoint, check);
            now.set(completion);
            return PAGES;
        }, (pages, check) -> {
            assertSame(PAGES, pages);
            assertSame(checkpoint, check);
            return RATINGS;
        }, (vendorId, fetchDate, fetchedAt, pages, ratings, check) -> {
            assertEquals(Optional.of(RATINGS), ratings);
            assertEquals(VENDOR, vendorId);
            assertEquals(LocalDate.of(2026, 9, 25), fetchDate);
            assertEquals(completion, fetchedAt);
            assertEquals(PAGES, pages);
            assertSame(checkpoint, check);
            return 1;
        }, checkpoint);
        assertEquals(1, count);
    }

    @Test
    void storesOffersEvenWhenCampaignReadFailsButDoesNotSwallowInterrupts() throws Exception {
        var count = FetchProductOffers.collect(VENDOR, Instant::now, _ -> PAGES,
                (_, _) -> { throw new IOException("Campaign service unavailable"); },
                (_, _, _, pages, ratings, _) -> {
                    assertSame(PAGES, pages);
                    assertEquals(Optional.empty(), ratings);
                    return 1;
                }, () -> {});
        assertEquals(1, count);
        assertThrows(InterruptedException.class, () -> FetchProductOffers.collect(VENDOR, Instant::now, _ -> PAGES,
                (_, _) -> { throw new InterruptedException(); },
                (_, _, _, _, _, _) -> fail("Interrupted fetch must not be stored"), () -> {}));
    }

    @Test
    void preservesThePreviousSnapshotIfStoppedAfterTheFetch() {
        var stopped = new AtomicBoolean();
        assertThrows(CancellationException.class, () -> FetchProductOffers.collect(VENDOR, Instant::now, _ -> {
            stopped.set(true);
            return PAGES;
        }, (_, _) -> fail("Cancelled fetch must not read campaigns"),
                (_, _, _, _, _, _) -> fail("Cancelled fetch must not be stored"), () -> {
            if (stopped.get()) throw new CancellationException();
        }));
    }

    @Test
    void propagatesFetchAndDatabaseFailuresToTheScheduler() {
        var fetchError = new IOException("Page 2 failed");
        assertSame(fetchError, assertThrows(IOException.class, () -> FetchProductOffers.collect(
                VENDOR, Instant::now, _ -> { throw fetchError; },
                (_, _) -> fail("Incomplete fetch must not read campaigns"),
                (_, _, _, _, _, _) -> fail("Incomplete fetch must not be stored"), () -> {})));

        var storeError = new SQLException("Cannot store snapshot");
        assertSame(storeError, assertThrows(SQLException.class, () -> FetchProductOffers.collect(
                VENDOR, Instant::now, _ -> PAGES, (_, _) -> RATINGS, (_, _, _, _, _, _) -> { throw storeError; }, () -> {})));
    }
}

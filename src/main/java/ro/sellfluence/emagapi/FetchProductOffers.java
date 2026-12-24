package ro.sellfluence.emagapi;

import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.UserPassword;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static java.util.logging.Level.INFO;

/** Collect one vendor's complete product_offer/read snapshot independently of the dashboard. */
public final class FetchProductOffers {
    private static final Logger logger = Logs.getConsoleAndFileLogger("FetchProductOffers", INFO, 10, 100_000);
    private static final ZoneId BUCHAREST = ZoneId.of("Europe/Bucharest");

    private FetchProductOffers() {}

    public static int fetchProductOffers(String alias, EmagMirrorDB db, Clock clock, Runnable checkpoint)
            throws IOException, InterruptedException, SQLException {
        checkpoint.run();
        var vendorId = db.requireVendorIdByAccount(alias);
        var credentials = UserPassword.findAlias(alias);
        if (credentials == null) {
            throw new IllegalStateException("No eMAG API credentials found for account " + alias);
        }
        var api = new EmagApi(credentials);
        return collect(vendorId, clock, api::readProductOfferPages, db::storeApiProductOfferSnapshot, checkpoint);
    }

    @FunctionalInterface
    interface PageReader {
        List<ProductOfferPage> read(Runnable checkpoint) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface SnapshotStore {
        int store(UUID vendorId, LocalDate fetchDate, Instant fetchedAt, List<ProductOfferPage> pages,
                  Runnable checkpoint) throws SQLException;
    }

    static int collect(UUID vendorId, InstantSource clock, PageReader reader, SnapshotStore store, Runnable checkpoint)
            throws IOException, InterruptedException, SQLException {
        checkpoint.run();
        var pages = reader.read(checkpoint);
        var fetchedAt = clock.instant();
        var fetchDate = fetchedAt.atZone(BUCHAREST).toLocalDate();
        checkpoint.run();
        var count = store.store(vendorId, fetchDate, fetchedAt, pages, checkpoint);
        logger.info(() -> "Stored %d API product offers for %s (vendor %s).".formatted(count, fetchDate, vendorId));
        return count;
    }
}

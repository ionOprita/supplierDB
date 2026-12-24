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
import java.util.Optional;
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
        return collect(vendorId, clock, api::readProductOfferPages, api::readCampaignRatings,
                db::storeApiProductOfferSnapshot, checkpoint);
    }

    @FunctionalInterface
    interface PageReader {
        List<ProductOfferPage> read(Runnable checkpoint) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface RatingReader {
        List<CampaignRating> read(List<ProductOfferPage> pages, Runnable checkpoint) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface SnapshotStore {
        int store(UUID vendorId, LocalDate fetchDate, Instant fetchedAt, List<ProductOfferPage> pages,
                  Optional<List<CampaignRating>> ratings, Runnable checkpoint) throws SQLException;
    }

    static int collect(UUID vendorId, InstantSource clock, PageReader reader, RatingReader ratingReader,
                       SnapshotStore store, Runnable checkpoint)
            throws IOException, InterruptedException, SQLException {
        checkpoint.run();
        var pages = reader.read(checkpoint);
        checkpoint.run();
        Optional<List<CampaignRating>> ratings;
        try {
            ratings = Optional.of(ratingReader.read(pages, checkpoint));
        } catch (IOException failure) {
            // Product prices and stock remain useful even when the campaign service is unavailable.
            logger.warning("Campaign ratings unavailable for vendor %s: %s".formatted(vendorId, failure.getMessage()));
            ratings = Optional.empty();
        }
        var fetchedAt = clock.instant();
        var fetchDate = fetchedAt.atZone(BUCHAREST).toLocalDate();
        checkpoint.run();
        var count = store.store(vendorId, fetchDate, fetchedAt, pages, ratings, checkpoint);
        logger.info("Stored %d API product offers for %s (vendor %s), new campaign ratings: %s."
                .formatted(count, fetchDate, vendorId, ratings.map(List::size).map(String::valueOf).orElse("unavailable")));
        return count;
    }
}

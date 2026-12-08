package ro.sellfluence.emagdashboard;

import com.bastiaanjansen.otp.TOTPGenerator;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.AriaRole;
import org.apache.hc.core5.net.URIBuilder;
import ro.sellfluence.db.AdsCampaignTable.AdsAdsetKey;
import ro.sellfluence.db.AdsCampaignTable.AdsAdsetReport;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.UserPassword;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static java.util.logging.Level.INFO;
import static java.util.logging.Level.SEVERE;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.sheetSupport.Conversions.toLocalDateTime;
import static ro.sellfluence.support.UsefulMethods.randomWait;

public class FetchAds {
    private static final Logger logger = Logs.getConsoleAndFileLogger("FetchAds", INFO, 10, 1_000_000);

    private static final int MAX_REQUEST_RETRIES = 4;
    private static final long INITIAL_RETRY_DELAY_MILLISECONDS = 10_000;
    private static final long INITIAL_UNAUTHORIZED_RETRY_DELAY_MILLISECONDS = 5_000;
    private static final long STOP_CHECK_INTERVAL_MILLISECONDS = 250;

    private static final Runnable noStopCheckpoint = () -> {};
    private static final ScopedValue<Runnable> stopCheckpoint = ScopedValue.newInstance();

    private static final Path cacheDirectory = Path.of("AdsJSON");

    private static final Pattern safeAlias = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private static class LocalDateTimeDeserializer extends ValueDeserializer<LocalDateTime> {

        @Override
        public LocalDateTime deserialize(JsonParser p, DeserializationContext ctxt) {
            return toLocalDateTime(p.getString());
        }
    }

    private static final JsonMapper objectMapper = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(
                    new SimpleModule()
                            .addDeserializer(LocalDateTime.class, new LocalDateTimeDeserializer())
            ).build();

    static class EMAGException extends RuntimeException {
        public final AdsResponse response;

        EMAGException(AdsResponse response) {
            super("eMAG Ads returned an error: %s (%s, %s)"
                    .formatted(response.error, response.code, response.status));
            this.response = response;
        }
    }

    record HttpResult(boolean ok, int status, String statusText, String body) {
    }

    @FunctionalInterface
    interface HttpFetcher {
        HttpResult fetch(String url);
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long milliseconds) throws InterruptedException;
    }

    record DownloadedPage<T>(List<T> items, int pageCount) {
    }

    static class UnauthorizedException extends RuntimeException {
        UnauthorizedException(String url) {
            super("eMAG Ads request failed with HTTP 401 Unauthorized for %s.".formatted(url));
        }
    }

    private static class UnauthorizedStreakException extends RuntimeException {
        UnauthorizedStreakException(UnauthorizedException cause) {
            super("Aborted after 3 consecutive URLs returned HTTP 401 despite retries.", cause);
        }
    }

    /** State belongs to one detail task, never to an account or a shared browser session. */
    static class DetailFetchProgress {
        private final List<String> issues = new ArrayList<>();
        private int consecutiveUnauthorized;

        HttpFetcher fetcher(HttpFetcher fetchOnce, Sleeper sleeper) {
            return url -> {
                var response = fetchWithRetry(url, fetchOnce, sleeper, true);
                if (response.ok()) {
                    consecutiveUnauthorized = 0;
                }
                return response;
            };
        }

        boolean skip(String message, UnauthorizedException failure) {
            issues.add(message);
            logger.log(WARNING, message + ". " + failure.getMessage());
            return ++consecutiveUnauthorized >= 3;
        }

        void run(Runnable action) {
            try {
                action.run();
            } catch (CancellationException stopped) {
                throw stopped;
            } catch (RuntimeException failure) {
                if (issues.isEmpty()) {
                    throw failure;
                }
                var messages = new ArrayList<String>();
                var reason = failure.getMessage();
                messages.add(reason == null ? "Task aborted: " + failure.getClass().getSimpleName()
                        : "Task aborted: " + reason.replaceAll("\\R", " "));
                messages.addAll(issues);
                throw new AdsPartialFailureException(messages, failure);
            }
            if (!issues.isEmpty()) {
                throw new AdsPartialFailureException(issues, null);
            }
        }
    }

    @FunctionalInterface
    interface ReportWriter<T> {
        void write(List<AdsAdsetReport<T>> reports) throws SQLException;
    }

    /** A failed page invalidates its whole report; only completed reports reach the writer. */
    static <K, T> void transferDetailReports(
            List<K> keys,
            Function<K, List<AdsAdsetReport<T>>> download,
            Function<K, String> skipMessage,
            ReportWriter<T> writer,
            DetailFetchProgress progress
    ) throws SQLException {
        var reports = new ArrayList<AdsAdsetReport<T>>();
        UnauthorizedStreakException abort = null;
        for (var key : keys) {
            checkStop();
            try {
                reports.addAll(download.apply(key));
            } catch (UnauthorizedException failure) {
                if (progress.skip(skipMessage.apply(key), failure)) {
                    abort = new UnauthorizedStreakException(failure);
                    break;
                }
            }
        }
        checkStop();
        try {
            writer.write(reports);
        } catch (SQLException | RuntimeException failure) {
            if (abort != null) {
                failure.addSuppressed(abort);
            }
            throw failure;
        }
        if (abort != null) {
            throw abort;
        }
    }

    /**
     * Fetch campaigns and their ad sets and store them in the database.
     *
     * @param alias     eMag user.
     * @param mirrorDB  database.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    public static void fetchAdsAndCampaigns(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate) {
        fetchAdsAndCampaigns(alias, mirrorDB, startDate, endDate, noStopCheckpoint);
    }

    public static void fetchAdsAndCampaigns(String alias, EmagMirrorDB mirrorDB, LocalDate startDate,
                                            LocalDate endDate, Runnable checkpoint) {
        checkpoint.run();
        var vendorId = requireVendorId(alias, mirrorDB);
        withPlaywrightSession(alias, (page, aliasCacheDirectory) ->
                transferAdsAndCampaignsToDB(page, aliasCacheDirectory, mirrorDB, vendorId, startDate, endDate),
                checkpoint);
    }

    /**
     * Fetch keywords for the ad sets stored in the database.
     *
     * @param alias     eMag user.
     * @param mirrorDB  database containing the campaign and ad set IDs.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    public static void fetchKeywords(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate) {
        fetchKeywords(alias, mirrorDB, startDate, endDate, noStopCheckpoint);
    }

    public static void fetchKeywords(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate,
                                     Runnable checkpoint) {
        checkpoint.run();
        var vendorId = requireVendorId(alias, mirrorDB);
        var progress = new DetailFetchProgress();
        progress.run(() -> withPlaywrightSession(alias, (page, aliasCacheDirectory) ->
                transferKeywordsToDB(page, aliasCacheDirectory, mirrorDB, vendorId, startDate, endDate, progress),
                checkpoint));
    }

    /**
     * Fetch search phrases for the campaigns and ad sets stored in the database.
     *
     * @param alias     eMag user.
     * @param mirrorDB  database containing the campaign and ad set IDs.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    public static void fetchSearchPhrases(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate) {
        fetchSearchPhrases(alias, mirrorDB, startDate, endDate, noStopCheckpoint);
    }

    public static void fetchSearchPhrases(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate,
                                          Runnable checkpoint) {
        checkpoint.run();
        var vendorId = requireVendorId(alias, mirrorDB);
        var progress = new DetailFetchProgress();
        progress.run(() -> withPlaywrightSession(alias, (page, aliasCacheDirectory) ->
                transferSearchPhrasesToDB(page, aliasCacheDirectory, mirrorDB, vendorId, startDate, endDate, progress),
                checkpoint));
    }

    /**
     * Fetch targeted products for the ad sets stored in the database.
     *
     * @param alias     eMag user.
     * @param mirrorDB  database containing the campaign and ad set IDs.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    public static void fetchTargetedProducts(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate) {
        fetchTargetedProducts(alias, mirrorDB, startDate, endDate, noStopCheckpoint);
    }

    public static void fetchTargetedProducts(String alias, EmagMirrorDB mirrorDB, LocalDate startDate, LocalDate endDate,
                                             Runnable checkpoint) {
        checkpoint.run();
        var vendorId = requireVendorId(alias, mirrorDB);
        var progress = new DetailFetchProgress();
        progress.run(() -> withPlaywrightSession(alias, (page, aliasCacheDirectory) ->
                transferTargetedProductsToDB(page, aliasCacheDirectory, mirrorDB, vendorId, startDate, endDate, progress),
                checkpoint));
    }

    private static UUID requireVendorId(String alias, EmagMirrorDB mirrorDB) {
        try {
            return mirrorDB.requireVendorIdByAccount(alias);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot resolve the Ads vendor for account " + alias + ".", e);
        }
    }

    public static void withPlaywrightSession(String alias, BiConsumer<Page, Path> transfer) {
        withPlaywrightSession(alias, transfer, noStopCheckpoint);
    }

    public static void withPlaywrightSession(String alias, BiConsumer<Page, Path> transfer, Runnable checkpoint) {
        withStopCheckpoint(checkpoint, () -> runPlaywrightSession(alias, transfer));
    }

    static void withStopCheckpoint(Runnable checkpoint, Runnable action) {
        ScopedValue.where(stopCheckpoint, Objects.requireNonNull(checkpoint)).run(action);
    }

    static boolean hasStopCheckpoint() {
        return stopCheckpoint.orElse(noStopCheckpoint) != noStopCheckpoint;
    }

    static void checkStop() {
        stopCheckpoint.orElse(noStopCheckpoint).run();
    }

    private static void runPlaywrightSession(String alias, BiConsumer<Page, Path> transfer) {
        checkStop();
        var aliasCacheDirectory = cacheDirectoryForAlias(cacheDirectory, alias);
        var user = requireCredentials(alias);
        setupCacheDirectory(aliasCacheDirectory);
        try (Playwright playwright = Playwright.create()) {
            checkStop();
            try (Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setChannel("chromium").setHeadless(false))) {
                checkStop();
                try (BrowserContext context = browser.newContext()) {
                    checkStop();
                    Page page = context.newPage();
                    if (!isOffline()) {
                        login(page, user);
                    }
                    checkStop();
                    transfer.accept(page, aliasCacheDirectory);
                }
            }
        } catch (PlaywrightException e) {
            checkStop();
            throw e;
        }
    }

    /**
     * Delete the cache for the given alias.
     *
     * @param alias account.
     */
    public static void deleteAdsCache(String alias) {
        deleteAdsCache(alias, noStopCheckpoint);
    }

    public static void deleteAdsCache(String alias, Runnable checkpoint) {
        deleteAdsCache(cacheDirectory, alias, checkpoint);
    }

    static void deleteAdsCache(Path root, String alias, Runnable checkpoint) {
        var aliasCacheDirectory = cacheDirectoryForAlias(root, alias);
        checkpoint.run();
        try (var stream = Files.newDirectoryStream(aliasCacheDirectory, "*.json")) {
            for (Path path : stream) {
                checkpoint.run();
                Files.deleteIfExists(path);
            }
        } catch (NoSuchFileException ignored) {
            // An account without a cache directory has nothing to delete.
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        checkpoint.run();
    }

    public static Path cacheDirectoryForAlias(Path root, String alias) {
        Objects.requireNonNull(root, "Cache root must not be null.");
        if (alias == null || !safeAlias.matcher(alias).matches()) {
            throw new IllegalArgumentException("Invalid eMAG Ads alias: %s".formatted(alias));
        }
        var normalizedRoot = root.toAbsolutePath().normalize();
        var aliasDirectory = normalizedRoot.resolve(alias).normalize();
        if (!normalizedRoot.equals(aliasDirectory.getParent())) {
            throw new IllegalArgumentException("eMAG Ads alias must identify one cache directory.");
        }
        return root.resolve(alias);
    }

    public static boolean isHeadless() {
        return booleanProperty("ads.headless", false);
    }

    private static boolean isOffline() {
        return booleanProperty("ads.offline", false);
    }

    private static boolean booleanProperty(String name, boolean defaultValue) {
        var value = System.getProperty(name);
        if (value == null) {
            return defaultValue;
        }
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException("System property %s must be either true or false.".formatted(name));
    }

    public static UserPassword requireCredentials(String alias) {
        var user = UserPassword.findAlias(alias);
        if (user == null) {
            throw new IllegalArgumentException("Unknown eMAG Ads alias: %s".formatted(alias));
        }
        validateCredentials(alias, user.getUsername(), user.getPassword(), user.getOtpAuth());
        return user;
    }

    public static void validateCredentials(String alias, String username, String password, String otpAuth) {
        if (username == null || username.isBlank()
                || password == null || password.isBlank()
                || otpAuth == null || otpAuth.isBlank()) {
            throw new IllegalStateException("Incomplete eMAG Ads credentials for alias %s.".formatted(alias));
        }
    }

    /**
     * Download campaigns and ad sets from eMag and store them in the database.
     *
     * @param page      Playwright session.
     * @param mirrorDB  database.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    private static void transferAdsAndCampaignsToDB(
            Page page,
            Path aliasCacheDirectory,
            EmagMirrorDB mirrorDB,
            UUID vendorId,
            LocalDate startDate,
            LocalDate endDate
    ) {
        var currentDate = startDate;
        while (currentDate.isBefore(endDate)) {
            checkStop();
            var campaigns = downloadAdsAndCampaigns(page, aliasCacheDirectory, currentDate);
            checkStop();
            try {
                var changedRows = mirrorDB.addOrUpdateAdsAndCampaigns(vendorId, campaigns);
                logger.log(INFO, "Inserted or updated %d campaign and ad set rows from %d campaigns for %s (vendor %s)."
                        .formatted(changedRows, campaigns.size(), currentDate, vendorId));
            } catch (SQLException e) {
                throw new RuntimeException("Error storing campaigns and ad sets in the database.", e);
            }
            currentDate = currentDate.plusDays(1);
        }
    }

    /**
     * Download keyword data using the ad set IDs stored in the database.
     *
     * @param page      Playwright session.
     * @param mirrorDB  database.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    private static void transferKeywordsToDB(
            Page page,
            Path aliasCacheDirectory,
            EmagMirrorDB mirrorDB,
            UUID vendorId,
            LocalDate startDate,
            LocalDate endDate,
            DetailFetchProgress progress
    ) {
        var adSetsByDate = readAdSetsByDate(mirrorDB, vendorId, startDate, endDate);
        var fetcher = progress.fetcher(url -> fetchOnce(page, url), Thread::sleep);
        for (var date : startDate.datesUntil(endDate).toList()) {
            try {
                transferDetailReports(
                        adSetsByDate.getOrDefault(date, List.of()),
                        adSet -> List.of(new AdsAdsetReport<>(adSet, downloadKeywords(
                                fetcher, aliasCacheDirectory, date, adSet.campaignId(), adSet.adsetId()))),
                        adSet -> "Skipped campaign %d adset %d for dates %s-%s"
                                .formatted(adSet.campaignId(), adSet.adsetId(), date, date),
                        reports -> {
                            var changedRows = mirrorDB.addOrUpdateAdsKeywords(reports);
                            var downloadedRows = reports.stream().mapToInt(report -> report.rows().size()).sum();
                            logger.log(INFO, "Inserted or updated %d keyword rows from %d downloaded rows for %s (vendor %s)."
                                    .formatted(changedRows, downloadedRows, date, vendorId));
                        },
                        progress
                );
            } catch (SQLException e) {
                throw new RuntimeException("Error storing keywords in the database.", e);
            }
        }
    }

    /**
     * Download search phrase data using the campaign and ad set IDs stored in the database.
     *
     * @param page      Playwright session.
     * @param mirrorDB  database.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    private static void transferSearchPhrasesToDB(
            Page page,
            Path aliasCacheDirectory,
            EmagMirrorDB mirrorDB,
            UUID vendorId,
            LocalDate startDate,
            LocalDate endDate,
            DetailFetchProgress progress
    ) {
        var adSetsByDate = readAdSetsByDate(mirrorDB, vendorId, startDate, endDate);
        var fetcher = progress.fetcher(url -> fetchOnce(page, url), Thread::sleep);
        for (var date : startDate.datesUntil(endDate).toList()) {
            var adSetsByCampaign = adSetsByDate.getOrDefault(date, List.of()).stream()
                    .collect(Collectors.groupingBy(AdsAdsetKey::campaignId, LinkedHashMap::new, Collectors.toList()));
            try {
                transferDetailReports(
                        new ArrayList<>(adSetsByCampaign.entrySet()),
                        campaign -> {
                            var phrases = downloadSearchPhrases(fetcher, aliasCacheDirectory, date, campaign.getKey());
                            var phrasesByAdSet = phrases.stream()
                                    .filter(phrase -> phrase.adsetId() != null)
                                    .collect(Collectors.groupingBy(AdsSearchPhrase::adsetId));
                            var reports = campaign.getValue().stream()
                                    .map(adSet -> new AdsAdsetReport<>(adSet,
                                            phrasesByAdSet.getOrDefault(adSet.adsetId(), List.of())))
                                    .toList();
                            var matchedRows = reports.stream().mapToInt(report -> report.rows().size()).sum();
                            if (matchedRows != phrases.size()) {
                                logger.log(WARNING, "Ignored %d search phrase rows for unknown ad sets in campaign %d on %s."
                                        .formatted(phrases.size() - matchedRows, campaign.getKey(), date));
                            }
                            return reports;
                        },
                        campaign -> "Skipped campaign %d for dates %s-%s (search phrases, all adsets)"
                                .formatted(campaign.getKey(), date, date),
                        reports -> {
                            var changedRows = mirrorDB.addOrUpdateAdsSearchPhrases(reports);
                            var matchedRows = reports.stream().mapToInt(report -> report.rows().size()).sum();
                            logger.log(INFO, "Inserted or updated %d search phrase rows from %d matched rows for %s (vendor %s)."
                                    .formatted(changedRows, matchedRows, date, vendorId));
                        },
                        progress
                );
            } catch (SQLException e) {
                throw new RuntimeException("Error storing search phrases in the database.", e);
            }
        }
    }

    /**
     * Download targeted product data using the ad set IDs stored in the database.
     *
     * @param page      Playwright session.
     * @param mirrorDB  database.
     * @param startDate First day to fetch.
     * @param endDate   End date not to be included.
     */
    private static void transferTargetedProductsToDB(
            Page page,
            Path aliasCacheDirectory,
            EmagMirrorDB mirrorDB,
            UUID vendorId,
            LocalDate startDate,
            LocalDate endDate,
            DetailFetchProgress progress
    ) {
        var adSetsByDate = readAdSetsByDate(mirrorDB, vendorId, startDate, endDate);
        var fetcher = progress.fetcher(url -> fetchOnce(page, url), Thread::sleep);
        for (var date : startDate.datesUntil(endDate).toList()) {
            try {
                transferDetailReports(
                        adSetsByDate.getOrDefault(date, List.of()),
                        adSet -> List.of(new AdsAdsetReport<>(adSet, downloadTargetedProducts(
                                fetcher, aliasCacheDirectory, date, adSet.campaignId(), adSet.adsetId()))),
                        adSet -> "Skipped campaign %d adset %d for dates %s-%s"
                                .formatted(adSet.campaignId(), adSet.adsetId(), date, date.plusDays(1)),
                        reports -> {
                            var changedRows = mirrorDB.addOrUpdateAdsTargetedProducts(reports);
                            var downloadedRows = reports.stream().mapToInt(report -> report.rows().size()).sum();
                            logger.log(INFO, "Inserted or updated %d targeted product rows from %d downloaded rows for %s (vendor %s)."
                                    .formatted(changedRows, downloadedRows, date, vendorId));
                        },
                        progress
                );
            } catch (SQLException e) {
                throw new RuntimeException("Error storing targeted products in the database.", e);
            }
        }
    }

    private static Map<LocalDate, List<AdsAdsetKey>> readAdSetsByDate(
            EmagMirrorDB mirrorDB,
            UUID vendorId,
            LocalDate startDate,
            LocalDate endDate
    ) {
        checkStop();
        try {
            return mirrorDB.getAdsAdsetKeys(vendorId, startDate, endDate).stream()
                    .collect(Collectors.groupingBy(AdsAdsetKey::reportDate, LinkedHashMap::new, Collectors.toList()));
        } catch (SQLException e) {
            throw new RuntimeException("Error reading campaign and ad set IDs from the database.", e);
        }
    }

    /**
     * Download campaigns and ad sets for one day.
     *
     * @param page Playwright session.
     * @param date for which to download the data.
     * @return Campaign and ad set snapshots for the date.
     */
    private static ArrayList<AdsCampaignSnapshot> downloadAdsAndCampaigns(
            Page page,
            Path aliasCacheDirectory,
            LocalDate date
    ) {
        var campaignList = new ArrayList<AdsCampaignSnapshot>();
        for (var campaign : downloadCampaigns(page, aliasCacheDirectory, date)) {
            checkStop();
            var adSetList = downloadAdSets(page, aliasCacheDirectory, date, campaign.id()).stream()
                    .map(adSet -> new AdSet(adSet, List.of(), List.of(), List.of()))
                    .toList();
            campaignList.add(new AdsCampaignSnapshot(date, campaign, adSetList));
        }
        return campaignList;
    }

    /**
     * Download campaign information for one day.
     *
     * @param page Playwright session.
     * @param date for which to download the data.
     * @return List of campaign data.
     */
    private static List<AdsCampaign> downloadCampaigns(Page page, Path aliasCacheDirectory, LocalDate date) {
        return downloadPages(
                page,
                pageNumber -> createCommonURI(date, pageNumber).appendPath("campaigns")
                        .setParameter("page", Integer.toString(pageNumber)),
                pageNumber -> aliasCacheDirectory.resolve("adsCampaigns_%s_%d.json".formatted(date, pageNumber)),
                AdsCampaignsResponse.class,
                response -> response.data.campaigns()
        );
    }

    /**
     * Download campaign information for one day.
     *
     * @param page Playwright session.
     * @param date for which to download the data.
     * @return List of campaign data.
     */
    private static List<AdsAdset> downloadAdSets(
            Page page,
            Path aliasCacheDirectory,
            LocalDate date,
            int campaignId
    ) {
        return downloadPages(
                page,
                pageNumber -> createCommonURI(date, pageNumber)
                        .appendPath("campaign/%d/adsets".formatted(campaignId))
                        .setParameter("page", Integer.toString(pageNumber))
                        .setParameter("campaignId", Integer.toString(campaignId)),
                pageNumber -> aliasCacheDirectory.resolve(
                        "adsAdSets_%s_%d_%d.json".formatted(date, pageNumber, campaignId)
                ),
                AdsCampaignAdSetsResponse.class,
                response -> response.data.adsets()
        );
    }

    /**
     * Download adset information for the given campaign and day.
     *
     * @param fetcher    HTTP fetcher with this detail task's retry and streak tracking.
     * @param date       for which to download the data.
     * @param campaignId selects the campaign.
     * @return List of campaign data.
     */
    private static List<AdsSearchPhrase> downloadSearchPhrases(
            HttpFetcher fetcher,
            Path aliasCacheDirectory,
            LocalDate date,
            int campaignId
    ) {
        return downloadPages(
                pageNumber -> createCommonURI(date, pageNumber)
                        .appendPath("campaigns/%d/search-phrases".formatted(campaignId))
                        .setParameter("page", Integer.toString(pageNumber)),
                pageNumber -> aliasCacheDirectory.resolve(
                        "adsSearchPhrases_%s_%d_%d.json".formatted(date, pageNumber, campaignId)
                ),
                AdsCampaignPhrasesResponse.class,
                response -> response.data.searchPhrases(),
                isOffline(),
                fetcher
        );
    }

    /**
     * Download targeted product information for the given campaign, adset, and day.
     *
     * @param fetcher    HTTP fetcher with this detail task's retry and streak tracking.
     * @param date       for which to download the data.
     * @param campaignId selects the campaign.
     * @param adSetId    selects the ad set within the campaign.
     * @return List of targeted product data.
     */
    private static List<AdsTargetedProduct> downloadTargetedProducts(
            HttpFetcher fetcher,
            Path aliasCacheDirectory,
            LocalDate date,
            int campaignId,
            int adSetId
    ) {
        return downloadPages(
                pageNumber -> createCommonURI(date, pageNumber)
                        .appendPath("campaigns/%d/adsets/%s/targeted-products".formatted(campaignId, adSetId))
                        .setParameter("page", Integer.toString(pageNumber))
                        .setParameter("perPage", "100")
                        .setParameter("dateEnd", date.plusDays(1).toString()),
                pageNumber -> aliasCacheDirectory.resolve(
                        "adsTargetedProducts_%s_%d_%d_%d.json"
                                .formatted(date, pageNumber, campaignId, adSetId)
                ),
                AdsCampaignTargetedProductsResponse.class,
                response -> response.data.docs(),
                isOffline(),
                fetcher
        );
    }

    /**
     * Download keyword information for the given campaign, adset, and day.
     *
     * @param fetcher    HTTP fetcher with this detail task's retry and streak tracking.
     * @param date       for which to download the data.
     * @param campaignId selects the campaign.
     * @param adSetId    selects the ad set within the campaign.
     * @return List of keyword data.
     */
    private static List<AdsKeyword> downloadKeywords(
            HttpFetcher fetcher,
            Path aliasCacheDirectory,
            LocalDate date,
            int campaignId,
            int adSetId
    ) {
        return downloadPages(
                pageNumber -> createCommonURI(date, pageNumber)
                        .appendPath("campaign/%d/keywords".formatted(campaignId))
                        .setParameter("page", Integer.toString(pageNumber))
                        .setParameter("campaignId", Integer.toString(campaignId))
                        .setParameter("adsetId", Integer.toString(adSetId)),
                pageNumber -> aliasCacheDirectory.resolve(
                        "adsKeywords_%s_%d_%d_%d.json".formatted(date, pageNumber, campaignId, adSetId)
                ),
                AdsCampaignKeywordsResponse.class,
                response -> response.data.keywords(),
                isOffline(),
                fetcher
        );
    }

    /**
     * Does the actual downloading of data from eMag and handles paging.
     *
     * @param page              Playwright session.
     * @param uriForPage        method which creates the URI.
     * @param pathForPage       method which creates the path for the cache file.
     * @param responseType      data type into which to decode the received JSON.
     * @param itemsFromResponse method which extracts the relevant data from the decoded JSON.
     * @return List of campaign data.
     */
    private static <T, R extends AdsResponse> List<T> downloadPages(
            Page page,
            IntFunction<URIBuilder> uriForPage,
            IntFunction<Path> pathForPage,
            Class<R> responseType,
            Function<R, List<T>> itemsFromResponse
    ) {
        return downloadPages(uriForPage, pathForPage, responseType, itemsFromResponse, isOffline(),
                url -> fetch(page, url));
    }

    static <T, R extends AdsResponse> List<T> downloadPages(
            IntFunction<URIBuilder> uriForPage,
            IntFunction<Path> pathForPage,
            Class<R> responseType,
            Function<R, List<T>> itemsFromResponse,
            boolean offlineMode,
            HttpFetcher fetcher
    ) {
        checkStop();
        var firstPage = pathForPage.apply(1);
        var marker = firstPage.resolveSibling(firstPage.getFileName() + ".incomplete");
        var interruptedReport = Files.exists(marker);
        if (offlineMode) {
            if (interruptedReport) {
                throw new IllegalStateException("Cannot read an incomplete eMAG Ads report offline: " + marker);
            }
            return collectPages(uriForPage, pathForPage, responseType, itemsFromResponse, CacheMode.OFFLINE, fetcher);
        }
        if (!interruptedReport) {
            if (!hasStopCheckpoint()) {
                return collectPages(uriForPage, pathForPage, responseType, itemsFromResponse, CacheMode.ONLINE, fetcher);
            }
            try {
                return collectPages(uriForPage, pathForPage, responseType, itemsFromResponse, CacheMode.CACHED_ONLY, fetcher);
            } catch (IncompleteCachedReport ignored) {
                // Refresh all pages together if only part of an earlier report is available.
            }
        }

        checkStop();
        markReportIncomplete(marker);
        var result = collectPages(uriForPage, pathForPage, responseType, itemsFromResponse, CacheMode.REFRESH, fetcher);
        markReportComplete(marker);
        return result;
    }

    private enum CacheMode {
        ONLINE, OFFLINE, CACHED_ONLY, REFRESH
    }

    private static final class IncompleteCachedReport extends RuntimeException {
    }

    private static <T, R extends AdsResponse> List<T> collectPages(
            IntFunction<URIBuilder> uriForPage,
            IntFunction<Path> pathForPage,
            Class<R> responseType,
            Function<R, List<T>> itemsFromResponse,
            CacheMode cacheMode,
            HttpFetcher fetcher
    ) {
        int pageNumber = 1;
        int totalPages = -1;
        List<T> result = new ArrayList<>();
        try {
            do {
                checkStop();
                var uri = uriForPage.apply(pageNumber).build();
                var path = pathForPage.apply(pageNumber);
                var downloadedPage = loadPage(
                        path,
                        uri.toASCIIString(),
                        pageNumber == 1,
                        cacheMode,
                        responseType,
                        itemsFromResponse,
                        fetcher
                );
                if (totalPages >= 0 && totalPages != downloadedPage.pageCount()) {
                    if (cacheMode == CacheMode.CACHED_ONLY) {
                        throw new IncompleteCachedReport();
                    }
                    if (cacheMode == CacheMode.REFRESH || hasStopCheckpoint()) {
                        throw new IllegalStateException("eMAG Ads page count changed while fetching " + uri);
                    }
                }
                result.addAll(downloadedPage.items());
                totalPages = downloadedPage.pageCount();
                pageNumber++;
            } while (pageNumber <= totalPages);
        } catch (URISyntaxException e) {
            throw new RuntimeException("Unexpected error when building the page URI.", e);
        }
        return result;
    }

    static <T, R extends AdsResponse> DownloadedPage<T> loadPage(
            Path path,
            String url,
            boolean doWait,
            boolean offlineMode,
            Class<R> responseType,
            Function<R, List<T>> itemsFromResponse,
            HttpFetcher fetcher
    ) {
        return loadPage(path, url, doWait, offlineMode ? CacheMode.OFFLINE : CacheMode.ONLINE,
                responseType, itemsFromResponse, fetcher);
    }

    private static <T, R extends AdsResponse> DownloadedPage<T> loadPage(
            Path path,
            String url,
            boolean doWait,
            CacheMode cacheMode,
            Class<R> responseType,
            Function<R, List<T>> itemsFromResponse,
            HttpFetcher fetcher
    ) {
        Objects.requireNonNull(path);
        Objects.requireNonNull(url);
        Objects.requireNonNull(responseType);
        Objects.requireNonNull(itemsFromResponse);
        Objects.requireNonNull(fetcher);

        checkStop();
        if (cacheMode != CacheMode.REFRESH && Files.exists(path)) {
            try {
                return decodePage(Files.readString(path), responseType, itemsFromResponse);
            } catch (IOException e) {
                if (cacheMode == CacheMode.CACHED_ONLY && e instanceof NoSuchFileException) {
                    throw new IncompleteCachedReport();
                }
                throw new RuntimeException("Error reading cached eMAG Ads response from %s.".formatted(path), e);
            } catch (CancellationException e) {
                throw e;
            } catch (RuntimeException e) {
                if (cacheMode == CacheMode.OFFLINE) {
                    throw new RuntimeException("Cached eMAG Ads response is invalid: %s".formatted(path), e);
                }
                if (cacheMode == CacheMode.CACHED_ONLY) {
                    throw new IncompleteCachedReport();
                }
                try {
                    Files.deleteIfExists(path);
                } catch (IOException deleteException) {
                    e.addSuppressed(deleteException);
                    throw new RuntimeException("Could not remove invalid eMAG Ads cache file %s."
                            .formatted(path), e);
                }
                logger.log(WARNING, "Removed invalid eMAG Ads cache file %s; downloading it again."
                        .formatted(path));
            }
        }

        if (cacheMode == CacheMode.CACHED_ONLY) {
            throw new IncompleteCachedReport();
        }
        if (cacheMode == CacheMode.OFFLINE) {
            throw new IllegalStateException("Could not load %s because ads.offline is true and no valid cache exists."
                    .formatted(url));
        }
        if (doWait) {
            waitForDashboard(0.05, 0.2);
        }
        checkStop();
        var httpResult = fetcher.fetch(url);
        if (!httpResult.ok()) {
            if (httpResult.status() == 401) {
                throw new UnauthorizedException(url);
            }
            throw new RuntimeException("eMAG Ads request failed with HTTP %d %s for %s."
                    .formatted(httpResult.status(), httpResult.statusText(), url));
        }

        var downloadedPage = decodePage(httpResult.body(), responseType, itemsFromResponse);
        checkStop();
        writeCachePage(path, httpResult.body());
        logger.log(INFO, "Retrieved %s and stored to %s.".formatted(url, path));
        return downloadedPage;
    }

    private static void markReportIncomplete(Path marker) {
        try {
            Files.createDirectories(marker.toAbsolutePath().normalize().getParent());
            Files.writeString(marker, "");
        } catch (IOException e) {
            throw new IllegalStateException("Could not mark eMAG Ads cache incomplete: " + marker, e);
        }
    }

    private static void markReportComplete(Path marker) {
        try {
            Files.deleteIfExists(marker);
        } catch (IOException e) {
            throw new IllegalStateException("Could not mark eMAG Ads cache complete: " + marker, e);
        }
    }

    private static void writeCachePage(Path path, String response) {
        try {
            var directory = Files.createDirectories(path.toAbsolutePath().normalize().getParent());
            var temporary = Files.createTempFile(directory, ".ads-", ".tmp");
            try {
                Files.writeString(temporary, response);
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new RuntimeException("Could not cache eMAG Ads response at %s.".formatted(path), e);
        }
    }

    private static HttpResult fetch(Page page, String url) {
        return fetchWithRetry(url, requestUrl -> fetchOnce(page, requestUrl), Thread::sleep);
    }

    static HttpResult fetchWithRetry(String url, HttpFetcher fetcher, Sleeper sleeper) {
        return fetchWithRetry(url, fetcher, sleeper, false);
    }

    static HttpResult fetchWithRetry(String url, HttpFetcher fetcher, Sleeper sleeper, boolean retryUnauthorized) {
        Objects.requireNonNull(url);
        Objects.requireNonNull(fetcher);
        Objects.requireNonNull(sleeper);

        for (var attempt = 0; ; attempt++) {
            checkStop();
            long initialDelay;
            String reason;
            try {
                var response = fetcher.fetch(url);
                checkStop();
                if (!retryUnauthorized || response.ok() || response.status() != 401 || attempt == MAX_REQUEST_RETRIES) {
                    return response;
                }
                reason = "returned HTTP 401 Unauthorized";
                initialDelay = INITIAL_UNAUTHORIZED_RETRY_DELAY_MILLISECONDS;
            } catch (PlaywrightException failure) {
                checkStop();
                if (attempt == MAX_REQUEST_RETRIES) {
                    throw failure;
                }
                reason = failure instanceof TimeoutError ? "timed out"
                        : "ended with PlaywrightException " + failure.getMessage();
                initialDelay = INITIAL_RETRY_DELAY_MILLISECONDS;
            }
            var retryDelay = initialDelay << attempt;
            logger.log(WARNING, "eMAG Ads request %s for %s. Retrying after %d s; retries remaining=%d."
                    .formatted(reason, url, retryDelay / 1_000, MAX_REQUEST_RETRIES - attempt));
            try {
                waitWithCheckpoint(retryDelay, sleeper);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(
                        "Interrupted while waiting to retry eMAG Ads request for %s.".formatted(url),
                        interrupted
                );
            }
        }
    }

    private static HttpResult fetchOnce(Page page, String url) {
        checkStop();
        var response = page.request().get(url);
        try {
            checkStop();
            return new HttpResult(response.ok(), response.status(), response.statusText(), response.text());
        } finally {
            response.dispose();
        }
    }

    static void waitForDashboard(double fromSeconds, double toSeconds) {
        if (!hasStopCheckpoint()) {
            randomWait(fromSeconds, toSeconds);
            return;
        }
        var delay = (long) (ThreadLocalRandom.current().nextDouble(fromSeconds, toSeconds) * 1_000);
        try {
            waitWithCheckpoint(delay, Thread::sleep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted during eMAG dashboard wait.", e);
        }
    }

    private static void waitWithCheckpoint(long delay, Sleeper sleeper) throws InterruptedException {
        var checkpoint = stopCheckpoint.orElse(noStopCheckpoint);
        if (checkpoint == noStopCheckpoint) {
            sleeper.sleep(delay);
            return;
        }
        while (delay > 0) {
            checkpoint.run();
            var interval = Math.min(delay, STOP_CHECK_INTERVAL_MILLISECONDS);
            sleeper.sleep(interval);
            delay -= interval;
        }
        checkpoint.run();
    }

    private static <T, R extends AdsResponse> DownloadedPage<T> decodePage(
            String json,
            Class<R> responseType,
            Function<R, List<T>> itemsFromResponse
    ) {
        var response = decodeJSON(json, responseType);
        if (response.meta == null || response.meta.pageCount() == null || response.meta.pageCount() < 0) {
            throw new IllegalArgumentException("eMAG Ads response has missing or invalid pagination metadata.");
        }
        var items = itemsFromResponse.apply(response);
        if (items == null) {
            throw new IllegalArgumentException("eMAG Ads response has no data collection.");
        }
        return new DownloadedPage<>(items, response.meta.pageCount());
    }

    /**
     * Generate the common part of each URI.
     *
     * @param date       date argument
     * @param pageNumber page number
     * @return URI builder object to which additional argument can be added.
     */
    private static URIBuilder createCommonURI(LocalDate date, int pageNumber) {
        URIBuilder uriBuilder = new URIBuilder(URI.create("https://advertising.emag.net/api/v1"));
        uriBuilder.addParameter("page", Integer.toString(pageNumber));
        uriBuilder.addParameter("perPage", "1000");
        uriBuilder.addParameter("dateStart", date.toString());
        uriBuilder.addParameter("dateEnd", date.toString());
        return uriBuilder;
    }

    /**
     * Decode the JSON into the desired class and handle error messages.
     *
     * @param json      as received from eMag.
     * @param valueType desired response type.
     * @param <T>       response type.
     * @return decoded value.
     * @throws EMAGException if the response represents an error.
     */
    private static <T extends AdsResponse> T decodeJSON(String json, Class<T> valueType) {
        T response;
        try {
            response = objectMapper.readValue(json, valueType);
        } catch (JacksonException e) {
            logger.log(SEVERE, "Cannot decode JSON %s".formatted(json));
            throw new RuntimeException("Error decoding JSON", e);
        }
        if (response.error != null && !response.error.isBlank()) {
            logger.log(SEVERE, "Error response %s: %s (%s, %s)".formatted(response.error, response.message, response.code, response.status));
            if (response.errors != null) {
                for (AdsError error : response.errors) {
                    logger.log(SEVERE, "%s: %s".formatted(error.propertyPath(), error.message()));
                }
            }
            throw new EMAGException(response);
        }
        return response;
    }

    /**
     * Perform all steps to log into the advertising dashboard.
     *
     * @param page Playwright instance.
     * @param user user information needed for the login.
     */
    private static void login(Page page, UserPassword user) {
        checkStop();
        page.navigate("https://auth.emag.net/login");
        waitForDashboard(1.0, 2.0);
        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Enter your username or e-mail")).dblclick();
        waitForDashboard(1.0, 1.5);
        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Enter your username or e-mail")).fill(user.getUsername());
        waitForDashboard(1.0, 1.5);
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Next")).click();
        waitForDashboard(1.0, 1.5);
        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Enter your password")).click();
        waitForDashboard(1.0, 1.5);
        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Enter your password")).fill(user.getPassword());
        waitForDashboard(1.0, 1.5);
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Login")).click();
        waitForDashboard(2.0, 7.0);
        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Introdu OTP")).click();
        waitForDashboard(1.0, 2.0);
        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Introdu OTP")).fill(genOTP(user.getOtpAuth()));
        waitForDashboard(1.0, 1.5);
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Logare")).click();
        waitForDashboard(2.0, 3.0);
        page.navigate("https://marketplace.emag.ro/dashboard");
        waitForDashboard(2.0, 3.0);
        page.navigate("https://advertising.emag.net/");
        waitForDashboard(5.0, 8.0);
    }


    private static String genOTP(String otpAuth) {
        var otpUri = URI.create(otpAuth);
        try {
            TOTPGenerator totp = TOTPGenerator.fromURI(otpUri);
            return totp.now();
        } catch (URISyntaxException e) {
            throw new RuntimeException("Error interpreting OTP URI", e);
        }
    }

    /**
     * Create the cache directory if it does not exist.
     */
    private static void setupCacheDirectory(Path directory) {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new RuntimeException("Could not create cache directory %s.".formatted(directory), e);
        }
    }
}

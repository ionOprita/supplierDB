package ro.sellfluence.apphelper;

import org.jspecify.annotations.Nullable;
import ro.sellfluence.app.ImportBnrExchangeRates;
import ro.sellfluence.app.ImportEmagMarketReports;
import ro.sellfluence.app.ImportProfitCalculatorReplacementRates;
import ro.sellfluence.app.PopulateDateComenziFromDB;
import ro.sellfluence.app.PopulateStornoAndReturns;
import ro.sellfluence.app.TransferReviews;
import ro.sellfluence.app.UpdateEmployeeSheetsFromDB;
import ro.sellfluence.app.UpdateProductEmployeeSheetTabsFromSheets;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.Task;
import ro.sellfluence.emagapi.EmagAccounts;
import ro.sellfluence.emagapi.FetchProductOffers;
import ro.sellfluence.emagdashboard.AdsPartialFailureException;
import ro.sellfluence.emagdashboard.FetchAds;
import ro.sellfluence.emagdashboard.FetchOffers;
import ro.sellfluence.googleapi.GoogleApiCancellation;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.UserPassword;
import ro.sellfluence.tracking.ImportTrackingProviders;
import ro.sellfluence.tracking.ImportTrackingRunner;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.google.common.base.Throwables.getStackTraceAsString;
import static java.util.logging.Level.WARNING;

/**
 * Schedules database-transfer tasks in independent serial lanes.
 *
 * <p>At most one task owns a lane at a time, while tasks in different lanes may execute concurrently. A lane is
 * claimed before work is submitted to the executor, so queued and already-running work are both represented by
 * {@link #laneStatuses()}.</p>
 */
public class BackgroundJob {

    public static final String emagApiLane = "emagApiLane";
    public static final String googleApiLane = "googleApiLane";
    public static final String emagDashboardLane = "emagDashboardLane";
    public static final String emagReviewsLane = "emagReviewsLane";
    public static final String localLane = "localLane";

    private static final Logger logger = Logs.getFileLogger("BackgroundJob", Level.INFO, 10, 1_000_000);
    private static final Duration pauseDuration = Duration.ofHours(1);
    private static final Duration executeHourly = Duration.ofHours(1);
    private static final Duration executeEveryFourHours = Duration.ofHours(4);
    private static final Duration executeDaily = Duration.ofDays(1);
    private static final Duration executeWeekly = Duration.ofDays(7);
    private static final String stoppedTaskMessage = "Stopped on request.";
    private static final Predicate<LocalDateTime> runAlways = _ -> true;
    private static final Predicate<LocalDateTime> runOnlyInTheMorning = time -> time.getHour() < 7;
    private static final Predicate<LocalDateTime> runOnlyInTheEvening = time -> time.getHour() >= 19;
    private static final Predicate<LocalDateTime> runOnlyOutOfOfficeHours = time -> time.getHour() < 7 || time.getHour() > 18;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Object taskControlLock = new Object();
    private final Map<String, Instant> pauseDeadlines = new HashMap<>();
    private final Map<String, LaneClaim> activeClaims = new HashMap<>();
    private final TaskStore taskStore;
    private final Executor executor;
    private final @Nullable ExecutorService ownedWorkers;
    private final Clock clock;
    private final List<TaskDefinition> taskDefinitions;
    private final Map<String, TaskDefinition> taskDefinitionsByName;
    private final Map<String, List<TaskDefinition>> taskDefinitionsByLane;

    /**
     * Create the production background-job scheduler with an owned worker pool sized to its configured lanes.
     *
     * @param db         application database
     * @param clock      scheduling clock; its zone must match the database session zone used for task timestamps
     * @param dashboardAliases all dashboard account aliases discovered from OTP-enabled credentials
     */
    public BackgroundJob(EmagMirrorDB db, Clock clock, List<String> dashboardAliases) {
        this(
                new DBTaskStore(Objects.requireNonNull(db, "db")),
                clock,
                productionTaskDefinitions(db, clock, dashboardAliases)
        );
    }

    /**
     * Construct with an owned worker pool, also allowing lifecycle tests without a database.
     */
    BackgroundJob(TaskStore taskStore, Clock clock, List<TaskDefinition> taskDefinitions) {
        this(taskStore, clock, taskDefinitions, null);
    }

    /**
     * Injectable construction seam for deterministic scheduler tests. The caller retains ownership of the executor.
     */
    BackgroundJob(TaskStore taskStore, Executor executor, Clock clock, List<TaskDefinition> taskDefinitions) {
        this(taskStore, clock, taskDefinitions, Objects.requireNonNull(executor, "executor"));
    }

    private BackgroundJob(TaskStore taskStore, Clock clock, List<TaskDefinition> taskDefinitions,
                          @Nullable Executor executor) {
        this.taskStore = Objects.requireNonNull(taskStore, "taskStore");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.taskDefinitions = List.copyOf(taskDefinitions);

        var byName = new LinkedHashMap<String, TaskDefinition>();
        var byLane = new LinkedHashMap<String, List<TaskDefinition>>();
        for (var taskDefinition : this.taskDefinitions) {
            if (byName.putIfAbsent(taskDefinition.name(), taskDefinition) != null) {
                throw new IllegalArgumentException("Duplicate background task name: " + taskDefinition.name());
            }
            byLane.computeIfAbsent(taskDefinition.lane(), _ -> new ArrayList<>()).add(taskDefinition);
        }
        this.taskDefinitionsByName = Collections.unmodifiableMap(byName);
        var immutableByLane = new LinkedHashMap<String, List<TaskDefinition>>();
        byLane.forEach((lane, definitions) -> immutableByLane.put(lane, List.copyOf(definitions)));
        this.taskDefinitionsByLane = Collections.unmodifiableMap(immutableByLane);

        registerConfiguredTasks();

        if (executor == null) {
            var workerNumber = new AtomicInteger();
            this.ownedWorkers = Executors.newFixedThreadPool(Math.max(1, taskDefinitionsByLane.size()), r -> {
                Thread thread = new Thread(r, "BackgroundJob-Worker-" + workerNumber.incrementAndGet());
                thread.setDaemon(true); // Don't prevent JVM shutdown
                return thread;
            });
            this.executor = ownedWorkers;
        } else {
            this.ownedWorkers = null;
            this.executor = executor;
        }
    }

    public enum RunStatus {
        ACCEPTED,
        BUSY,
        UNKNOWN_TASK,
        SHUTTING_DOWN
    }

    /**
     * Result of a manual run request.
     */
    public record RunResult(RunStatus status, @Nullable String blockingTaskName) {
    }

    /**
     * Current state and configured task names for one serial lane.
     */
    public record LaneStatus(String lane, @Nullable String activeTaskName, List<String> taskNames) {
        public LaneStatus {
            taskNames = List.copyOf(taskNames);
        }
    }

    /**
     * Return every configured lane in stable configuration order.
     */
    public List<LaneStatus> laneStatuses() {
        synchronized (taskControlLock) {
            return taskDefinitionsByLane.entrySet().stream()
                    .map(entry -> {
                        var claim = activeClaims.get(entry.getKey());
                        return new LaneStatus(
                                entry.getKey(),
                                claim == null ? null : claim.definition.name(),
                                entry.getValue().stream().map(TaskDefinition::name).toList()
                        );
                    })
                    .toList();
        }
    }
    
    public enum PauseResult {
        UPDATED,
        UNKNOWN_TASK
    }

    public enum StopResult {
        ACCEPTED,
        NOT_RUNNING,
        UNKNOWN_TASK
    }

    @FunctionalInterface
    interface CheckedAction {
        void run() throws Exception;
    }

    @FunctionalInterface
    interface StoppableAction {
        void run(Runnable checkpoint) throws Exception;
    }

    /**
     * Persistence seam kept package-private so scheduler behaviour can be tested without a database.
     */
    interface TaskStore {
        int registerTasks(List<String> taskNames) throws SQLException;

        List<Task> getAllTasks() throws SQLException;

        int startTask(String name) throws SQLException;

        int endTask(String name, String error) throws SQLException;

        int endTask(String name, Throwable error) throws SQLException;
    }

    /**
     * Immutable scheduling definition. Definition order is the priority order within a lane.
     * Intervals are measured from the latest attempt's start. A cooperative stop uses a one-hour interval.
     */
    record TaskDefinition(
            String name,
            String lane,
            Duration interval,
            Duration failureRetryInterval,
            Predicate<LocalDateTime> timePredicate,
            @Nullable String prerequisiteTaskName,
            boolean stoppable,
            StoppableAction action
    ) {
        TaskDefinition {
            if (name.isBlank()) {
                throw new IllegalArgumentException("Task name must not be blank");
            }
            if (lane.isBlank()) {
                throw new IllegalArgumentException("Task lane must not be blank");
            }
            if (interval.isNegative() || failureRetryInterval.isNegative()) {
                throw new IllegalArgumentException("Task intervals must not be negative");
            }
            Objects.requireNonNull(timePredicate, "timePredicate");
            Objects.requireNonNull(action, "action");
        }

        TaskDefinition(
                String name,
                String lane,
                Duration interval,
                Duration failureRetryInterval,
                Predicate<LocalDateTime> timePredicate,
                @Nullable String prerequisiteTaskName,
                CheckedAction action
        ) {
            this(name, lane, interval, failureRetryInterval, timePredicate, prerequisiteTaskName,
                    false, adaptAction(action));
        }

        TaskDefinition(
                String name,
                String lane,
                Duration interval,
                Predicate<LocalDateTime> timePredicate,
                CheckedAction action
        ) {
            this(name, lane, interval, interval, timePredicate, null, action);
        }

        private static StoppableAction adaptAction(CheckedAction action) {
            Objects.requireNonNull(action, "action");
            return _ -> action.run();
        }
    }

    private static List<TaskDefinition> productionTaskDefinitions(
            EmagMirrorDB db,
            Clock clock,
            List<String> dashboardAliases
    ) {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(clock, "clock");

        var definitions = new ArrayList<TaskDefinition>();
        definitions.add(importTrackingTask(
                checkpoint -> ImportTrackingRunner.run(db.importTracking(), new ImportTrackingProviders(), checkpoint)
        ));
        definitions.add(bnrExchangeRatesTask(checkpoint -> ImportBnrExchangeRates.refresh(db.exchangeRates(), checkpoint)));
        definitions.addAll(googleApiTaskDefinitions(db, clock));
        definitions.addAll(emagApiTaskDefinitions(db));
        definitions.addAll(apiProductOfferTaskDefinitions(db, clock, EmagAccounts.getAccounts(db)));

        definitions.add(reviewsTask(checkpoint -> FetchReviews.fetchReviews(db, clock, checkpoint)));
        if ("Linux".equalsIgnoreCase(System.getProperty("os.name"))) {
            definitions.add(systemUsageTask(checkpoint -> {
                var sampledAt = clock.instant();
                if (db.hasSystemUsageSample(sampledAt)) return;

                var sample = LinuxSystemUsage.collect(sampledAt, checkpoint);
                checkpoint.run();
                if (!sample.hasMeasurements()) {
                    throw new IllegalStateException("No system usage measurements were available.");
                }
                db.saveSystemUsage(sample);
            }));
        }
        definitions.addAll(dashboardTaskDefinitions(db, clock, dashboardAliases));
        return List.copyOf(definitions);
    }

    static TaskDefinition systemUsageTask(StoppableAction action) {
        return new TaskDefinition("Collect system usage", localLane, executeHourly, executeHourly,
                runAlways, null, true, action);
    }

    static TaskDefinition importTrackingTask(StoppableAction action) {
        return new TaskDefinition(
                "Refresh import shipment tracking", "importTrackingLane", executeHourly, executeHourly,
                runAlways, null, true, action
        );
    }

    static TaskDefinition bnrExchangeRatesTask(StoppableAction action) {
        return new TaskDefinition(
                "Fetch BNR exchange rates", "exchangeRatesLane", executeDaily, executeHourly,
                runAlways, null, true, action
        );
    }

    static List<TaskDefinition> googleApiTaskDefinitions(EmagMirrorDB db, Clock clock) {
        return List.of(
                googleApiTask("Transfer product reviews to Google Sheets", executeDaily, runOnlyInTheMorning,
                        checkpoint -> TransferReviews.transferReviews(db, clock, checkpoint)),
                googleApiTask("Populate products from sheets", executeHourly, runAlways,
                        checkpoint -> PopulateProductsTableFromSheets.updateProductTable(db, checkpoint)),
                googleApiTask("Update employee sheet tabs in product table", executeHourly, runAlways,
                        checkpoint -> UpdateProductEmployeeSheetTabsFromSheets.updateEmployeeSheetTabs(db, checkpoint)),
                googleApiTask("Transfer to storno and return sheets", executeHourly, runAlways, checkpoint -> {
                    db.updateStornoTable();
                    checkpoint.run();
                    PopulateStornoAndReturns.updateSpreadsheets(db, checkpoint);
                }),
                googleApiTask("Import profit calculator replacement rates", executeDaily, runAlways,
                        checkpoint -> ImportProfitCalculatorReplacementRates.refresh(db, clock, checkpoint)),
                googleApiTask("Transfer to order and GMV sheets for 2026", executeHourly, runAlways,
                        checkpoint -> new PopulateDateComenziFromDB(2026).updateSpreadsheets(db, checkpoint)),
                googleApiTask("Transfer to employee sheet", executeHourly, runOnlyOutOfOfficeHours,
                        checkpoint -> UpdateEmployeeSheetsFromDB.updateSheets(db, checkpoint)),
                googleApiTask(ImportEmagMarketReports.TASK_NAME, executeDaily, _ -> false,
                        checkpoint -> ImportEmagMarketReports.refresh(db, checkpoint))
        );
    }

    private static TaskDefinition googleApiTask(String name, Duration interval,
                                                Predicate<LocalDateTime> timePredicate, StoppableAction action) {
        return new TaskDefinition(name, googleApiLane, interval, executeHourly, timePredicate, null, true,
                checkpoint -> GoogleApiCancellation.callWithCheckpoint(checkpoint, () -> {
                    action.run(checkpoint);
                    return null;
                }));
    }

    static List<TaskDefinition> emagApiTaskDefinitions(EmagMirrorDB db) {
        return List.of(
                emagApiTask(db, "Fetch new orders from eMAG and update GMV in DB",
                        executeEveryFourHours, executeHourly, runAlways,
                        checkpoint -> FetchEmagAPI.fetchNewOrders(db, checkpoint)),
                emagApiTask(db, "Fetch not finalized orders from last 30 days eMAG and update GMV in DB",
                        executeEveryFourHours, executeEveryFourHours, runAlways,
                        checkpoint -> FetchEmagAPI.fetchOrdersNotFinalizedInDB(db, true, checkpoint)),
                emagApiTask(db, "Fetch not finalized orders and update GMV in DB",
                        executeDaily, executeDaily, runOnlyOutOfOfficeHours,
                        checkpoint -> FetchEmagAPI.fetchOrdersNotFinalizedInDB(db, false, checkpoint)),
                emagApiTask(db, "Fetch storno orders from eMAG and update GMV in DB",
                        executeEveryFourHours, executeEveryFourHours, runAlways,
                        checkpoint -> FetchEmagAPI.fetchStornoOrders(db, checkpoint)),
                emagApiTask(db, "Fetch RMAs from eMAG and update GMV in DB",
                        executeEveryFourHours, executeEveryFourHours, runAlways,
                        checkpoint -> FetchEmagAPI.fetchRMAs(db, checkpoint)),
                emagApiTask(db, "Refetch some from eMAG and update GMV in DB",
                        executeWeekly, executeDaily, runAlways,
                        checkpoint -> FetchEmagAPI.fetchAndStoreToDBProbabilistic(db, checkpoint))
        );
    }

    private static TaskDefinition emagApiTask(EmagMirrorDB db, String name, Duration interval,
                                              Duration failureRetryInterval, Predicate<LocalDateTime> timePredicate,
                                              StoppableAction fetch) {
        return new TaskDefinition(
                name, emagApiLane, interval, failureRetryInterval, timePredicate, null, true, checkpoint -> {
                    fetch.run(checkpoint);
                    checkpoint.run();
                    db.updateGMVTable();
                }
        );
    }

    static List<TaskDefinition> apiProductOfferTaskDefinitions(EmagMirrorDB db, Clock clock, List<UserPassword> accounts) {
        // Share the API lane with order and RMA fetches, without their GMV refresh.
        return accounts.stream().map(UserPassword::getAlias).distinct()
                .map(alias -> new TaskDefinition(
                        "Fetch API product offers for " + alias, emagApiLane, executeHourly, executeHourly,
                        runOnlyInTheEvening, null, true,
                        checkpoint -> FetchProductOffers.fetchProductOffers(alias, db, clock, checkpoint)))
                .toList();
    }

    static List<TaskDefinition> dashboardTaskDefinitions(EmagMirrorDB db, Clock clock, List<String> aliases) {
        var definitions = new ArrayList<TaskDefinition>();
        for (var alias : aliases.stream().distinct().toList()) {
            addDashboardTasks(definitions, db, clock, alias);
        }
        return List.copyOf(definitions);
    }

    private static void addDashboardTasks(List<TaskDefinition> definitions, EmagMirrorDB db, Clock clock, String alias) {
        final var lane = emagDashboardLane + ":" + alias;
        // Offers have priority when due, while sharing the account's serial lane prevents overlapping logins.
        definitions.add(offersTask(alias, checkpoint -> FetchOffers.fetchOffers(alias, db, clock, checkpoint)));
        var campaignsTaskName = adsCampaignsTaskName(alias);
        definitions.add(adsTask(
                campaignsTaskName,
                lane,
                null,
                clock,
                (startDate, endDate, checkpoint) -> FetchAds.fetchAdsAndCampaigns(alias, db, startDate, endDate, checkpoint)
        ));
        definitions.add(adsTask(
                "Fetch Ads keywords for " + alias,
                lane,
                campaignsTaskName,
                clock,
                (startDate, endDate, checkpoint) -> FetchAds.fetchKeywords(alias, db, startDate, endDate, checkpoint)
        ));
        definitions.add(adsTask(
                "Fetch Ads search phrases for " + alias,
                lane,
                campaignsTaskName,
                clock,
                (startDate, endDate, checkpoint) -> FetchAds.fetchSearchPhrases(alias, db, startDate, endDate, checkpoint)
        ));
        definitions.add(adsTask(
                "Fetch Ads targeted products for " + alias,
                lane,
                campaignsTaskName,
                clock,
                (startDate, endDate, checkpoint) -> FetchAds.fetchTargetedProducts(alias, db, startDate, endDate, checkpoint)
        ));
        definitions.add(new TaskDefinition(
                "Delete cached files for " + alias,
                localLane,
                executeDaily,
                executeHourly,
                runOnlyInTheEvening,
                null,
                true,
                checkpoint -> FetchAds.deleteAdsCache(alias, checkpoint)
        ));
    }

    static String adsCampaignsTaskName(String alias) {
        return "Fetch Ads campaigns and ad sets for " + alias;
    }

    static TaskDefinition offersTask(String alias, StoppableAction action) {
        return new TaskDefinition(
                "Fetch offers for " + alias,
                emagDashboardLane + ":" + alias,
                executeHourly,
                executeHourly,
                runOnlyInTheEvening,
                null,
                true,
                action
        );
    }

    static TaskDefinition reviewsTask(StoppableAction action) {
        return new TaskDefinition(
                "Fetch product reviews from eMAG",
                emagReviewsLane,
                executeDaily,
                executeHourly,
                runOnlyInTheEvening,
                null,
                true,
                action
        );
    }

    @FunctionalInterface
    interface DateRangeAction {
        void run(LocalDate startDate, LocalDate endDate, Runnable checkpoint) throws Exception;
    }

    static TaskDefinition adsTask(
            String name,
            String lane,
            @Nullable String prerequisiteTaskName,
            Clock clock,
            DateRangeAction action
    ) {
        return new TaskDefinition(
                name,
                lane,
                executeDaily,
                executeHourly,
                runOnlyInTheMorning,
                prerequisiteTaskName,
                true,
                checkpoint -> {
                    var endDate = LocalDate.now(clock);
                    action.run(endDate.minusDays(31), endDate, checkpoint);
                }
        );
    }

    private void registerConfiguredTasks() {
        try {
            taskStore.registerTasks(taskDefinitions.stream().map(TaskDefinition::name).toList());
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to register configured background tasks", e);
        }
    }

    /**
     * Load the history and submit at most one eligible task for every idle lane.
     */
    public void performWork() {
        if (!running.get()) {
            return;
        }

        try {
            logger.info("BackgroundJob: Starting work cycle");
            var taskInfos = taskStore.getAllTasks();
            var tasksByName = new HashMap<String, Task>();
            taskInfos.forEach(task -> tasksByName.put(task.name(), task));
            var now = LocalDateTime.now(clock);

            for (var laneEntry : taskDefinitionsByLane.entrySet()) {
                submitFirstEligibleTask(laneEntry.getKey(), laneEntry.getValue(), tasksByName, now);
            }
            logger.info("BackgroundJob: Work cycle completed");
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "BackgroundJob encountered an error: " + getStackTraceAsString(e));
            throw new RuntimeException("Background job failed", e);
        }
    }

    private void submitFirstEligibleTask(
            String lane,
            List<TaskDefinition> definitions,
            Map<String, Task> tasksByName,
            LocalDateTime now
    ) {
        if (isLaneClaimed(lane)) {
            return;
        }
        for (var definition : definitions) {
            if (isTaskPaused(definition.name()) || !isEligible(definition, tasksByName, now)) {
                continue;
            }
            var claim = tryClaimForAutomaticRun(definition);
            if (claim != null) {
                submitClaimedRunner(definition, claim, false);
                return;
            }
            if (!running.get() || isLaneClaimed(lane)) {
                return;
            }
        }
    }

    private boolean isEligible(TaskDefinition definition, Map<String, Task> tasksByName, LocalDateTime now) {
        var taskInfo = tasksByName.get(definition.name());
        if (isRunning(taskInfo)) {
            return false;
        }
        if (!intervalElapsed(definition, taskInfo, now)) {
            return false;
        }
        if (!definition.timePredicate().test(now)) {
            return false;
        }
        return prerequisiteSatisfied(definition, taskInfo, tasksByName);
    }

    private static boolean intervalElapsed(TaskDefinition definition, @Nullable Task taskInfo, LocalDateTime now) {
        if (taskInfo == null || taskInfo.started() == null) {
            return true;
        }
        if (definition.stoppable() && stoppedTaskMessage.equals(taskInfo.error())) {
            return !taskInfo.started().plus(executeHourly).isAfter(now);
        }
        var interval = wasSuccessful(taskInfo) ? definition.interval() : definition.failureRetryInterval();
        return !taskInfo.started().plus(interval).isAfter(now);
    }

    private static boolean prerequisiteSatisfied(
            TaskDefinition definition,
            @Nullable Task taskInfo,
            Map<String, Task> tasksByName
    ) {
        var prerequisiteName = definition.prerequisiteTaskName();
        if (prerequisiteName == null) {
            return true;
        }

        var prerequisite = tasksByName.get(prerequisiteName);
        if (prerequisite == null
                || prerequisite.terminated() == null
                || prerequisite.lastSuccessfulRun() == null
                || !wasSuccessful(prerequisite)) {
            return false;
        }
        return prerequisite.lastSuccessfulRun().isAfter(getLastSuccessfulRun(taskInfo));
    }

    private static boolean wasSuccessful(Task task) {
        return task.error() == null || task.error().isBlank();
    }

    private static boolean isRunning(@Nullable Task task) {
        return task != null && task.started() != null && task.terminated() == null;
    }

    /**
     * Each pause starts a new hour from the time of the request. Resume clears the deadline immediately.
     */
    public PauseResult setTaskPaused(String taskName, boolean paused) {
        if (!taskDefinitionsByName.containsKey(taskName)) {
            return PauseResult.UNKNOWN_TASK;
        }
        synchronized (taskControlLock) {
            if (paused) {
                pauseDeadlines.put(taskName, clock.instant().plus(pauseDuration));
            } else {
                pauseDeadlines.remove(taskName);
            }
        }
        return PauseResult.UPDATED;
    }

    public List<String> stoppableTaskNames() {
        return taskDefinitions.stream().filter(TaskDefinition::stoppable).map(TaskDefinition::name).toList();
    }

    public List<String> stoppingTaskNames() {
        synchronized (taskControlLock) {
            return activeClaims.values().stream()
                    .filter(claim -> claim.stopRequested)
                    .map(claim -> claim.definition.name())
                    .toList();
        }
    }

    /** Request a stop for the current attempt, including work already claimed but still queued. */
    public StopResult requestStop(String taskName) {
        var definition = taskDefinitionsByName.get(taskName);
        if (definition == null || !definition.stoppable()) {
            return StopResult.UNKNOWN_TASK;
        }
        synchronized (taskControlLock) {
            var claim = activeClaims.get(definition.lane());
            if (claim == null || claim.definition != definition || claim.finishing) {
                return StopResult.NOT_RUNNING;
            }
            claim.stopRequested = true;
            return StopResult.ACCEPTED;
        }
    }

    /** Request a stop for every stoppable current attempt and return the number newly signaled. */
    public int requestStopAll() {
        synchronized (taskControlLock) {
            return signalActiveStops();
        }
    }

    // Caller holds taskControlLock.
    private int signalActiveStops() {
        int signaled = 0;
        for (var claim : activeClaims.values()) {
            if (claim.definition.stoppable() && !claim.finishing && !claim.stopRequested) {
                claim.stopRequested = true;
                signaled++;
            }
        }
        return signaled;
    }

    /**
     * Set the same one-hour deadline for every configured task atomically. Already claimed tasks may finish,
     * and manual runs remain available.
     */
    public void pauseAllTasks() {
        synchronized (taskControlLock) {
            var until = clock.instant().plus(pauseDuration);
            taskDefinitionsByName.keySet().forEach(name -> pauseDeadlines.put(name, until));
        }
    }

    /**
     * Resume automatic scheduling for all paused tasks atomically. Normal scheduling checks still apply.
     */
    public void resumeAllTasks() {
        synchronized (taskControlLock) {
            pauseDeadlines.clear();
        }
    }

    public Set<String> pausedTaskNames() {
        return pausedTaskDeadlines().keySet();
    }

    public Map<String, Instant> pausedTaskDeadlines() {
        synchronized (taskControlLock) {
            var now = clock.instant();
            pauseDeadlines.values().removeIf(until -> !until.isAfter(now));
            return Map.copyOf(pauseDeadlines);
        }
    }

    private boolean isTaskPaused(String taskName) {
        synchronized (taskControlLock) {
            var until = pauseDeadlines.get(taskName);
            if (until == null) return false;
            if (until.isAfter(clock.instant())) return true;
            pauseDeadlines.remove(taskName);
            return false;
        }
    }

    /**
     * Manual runs bypass timing, pause, and dependency checks but must claim the task's lane.
     */
    public RunResult requestRun(String taskName) {
        if (!running.get()) {
            logger.info(() -> "Manual run rejected for \"" + taskName + "\": scheduler is shutting down.");
            return new RunResult(RunStatus.SHUTTING_DOWN, null);
        }

        var definition = taskDefinitionsByName.get(taskName);
        if (definition == null) {
            logger.info(() -> "Manual run rejected for unknown task \"" + taskName + "\".");
            return new RunResult(RunStatus.UNKNOWN_TASK, null);
        }

        var claimAttempt = tryClaimForManualRun(definition);
        if (claimAttempt.shuttingDown()) {
            return new RunResult(RunStatus.SHUTTING_DOWN, null);
        }
        var blockingTaskName = claimAttempt.blockingTaskName();
        if (blockingTaskName != null) {
            logger.info(() -> "Manual run rejected for \"" + taskName + "\": \"" + blockingTaskName
                    + "\" is already running or starting in lane \"" + definition.lane() + "\".");
            return new RunResult(RunStatus.BUSY, blockingTaskName);
        }
        var claim = Objects.requireNonNull(claimAttempt.claim());

        logger.info(() -> "Manual run for \"" + taskName + "\" reserved lane \"" + definition.lane() + "\".");
        if (submitClaimedRunner(definition, claim, true)) {
            return new RunResult(RunStatus.ACCEPTED, null);
        }
        return new RunResult(RunStatus.SHUTTING_DOWN, null);
    }

    private ManualClaimAttempt tryClaimForManualRun(TaskDefinition definition) {
        synchronized (taskControlLock) {
            if (!running.get()) {
                return new ManualClaimAttempt(null, null, true);
            }
            var existingClaim = activeClaims.get(definition.lane());
            if (existingClaim != null) {
                return new ManualClaimAttempt(null, existingClaim.definition.name(), false);
            }
            var claim = new LaneClaim(definition);
            activeClaims.put(definition.lane(), claim);
            return new ManualClaimAttempt(claim, null, false);
        }
    }

    private @Nullable LaneClaim tryClaimForAutomaticRun(TaskDefinition definition) {
        synchronized (taskControlLock) {
            if (!running.get()
                    || activeClaims.containsKey(definition.lane())
                    || isTaskPaused(definition.name())) {
                return null;
            }
            var claim = new LaneClaim(definition);
            activeClaims.put(definition.lane(), claim);
            return claim;
        }
    }

    private boolean submitClaimedRunner(TaskDefinition definition, LaneClaim claim, boolean manual) {
        try {
            executor.execute(() -> executeClaimedRunner(definition, claim));
            return true;
        } catch (RejectedExecutionException e) {
            releaseClaim(claim);
            logger.info(() -> (manual ? "Manual run" : "Automatic run") + " rejected for \""
                    + definition.name() + "\": executor did not accept the task.");
            return false;
        } catch (RuntimeException e) {
            releaseClaim(claim);
            logger.log(WARNING, (manual ? "Manual run" : "Automatic run")
                    + " could not be submitted for \"" + definition.name() + "\".", e);
            return false;
        }
    }

    private void executeClaimedRunner(TaskDefinition definition, LaneClaim claim) {
        var taskName = definition.name();
        logger.info(() -> "Task \"" + taskName + "\" is starting in lane \"" + definition.lane() + "\".");
        try {
            try {
                taskStore.startTask(taskName);
                claim.checkpoint();
                definition.action().run(claim::checkpoint);
            } finally {
                synchronized (taskControlLock) {
                    claim.finishing = true;
                }
            }
            claim.checkpoint();
            taskStore.endTask(taskName, "");
            logger.info(() -> "Task \"" + taskName + "\" completed successfully.");
        } catch (TaskStoppedException e) {
            try {
                taskStore.endTask(taskName, e.getMessage());
                logger.info(() -> "Task \"" + taskName + "\" stopped on request.");
            } catch (SQLException databaseException) {
                logger.log(WARNING, "Could not record stop for task \"" + taskName + "\".", databaseException);
            }
        } catch (Exception e) {
            try {
                if (e instanceof AdsPartialFailureException) {
                    taskStore.endTask(taskName, e.getMessage());
                } else {
                    taskStore.endTask(taskName, e);
                }
            } catch (SQLException databaseException) {
                e.addSuppressed(databaseException);
            }
            logger.log(WARNING, taskName + " ended with an error.", e);
        } finally {
            releaseClaim(claim);
        }
    }

    private boolean isLaneClaimed(String lane) {
        synchronized (taskControlLock) {
            return activeClaims.containsKey(lane);
        }
    }

    private void releaseClaim(LaneClaim claim) {
        synchronized (taskControlLock) {
            activeClaims.remove(claim.definition.lane(), claim);
        }
    }

    private static LocalDateTime getLastSuccessfulRun(@Nullable Task taskInfo) {
        var lastSuccessfulRun = taskInfo == null ? null : taskInfo.lastSuccessfulRun();
        return lastSuccessfulRun == null ? LocalDateTime.MIN : lastSuccessfulRun;
    }

    /**
     * Prevent new submissions, signal stoppable attempts and release scheduler claims.
     * An owned worker pool gets up to ten seconds to finish before its tasks are interrupted.
     * Injected executors remain the caller's responsibility.
     */
    public void shutdown() {
        synchronized (taskControlLock) {
            running.set(false);
            signalActiveStops();
            activeClaims.clear();
        }
        logger.info("BackgroundJob: Shutdown requested");
        if (ownedWorkers != null) {
            ownedWorkers.shutdown();
            try {
                if (!ownedWorkers.awaitTermination(10, TimeUnit.SECONDS)) {
                    logger.warning("Forcing shutdown of background-job workers.");
                    ownedWorkers.shutdownNow();
                }
            } catch (InterruptedException e) {
                ownedWorkers.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class LaneClaim {
        private final TaskDefinition definition;
        private volatile boolean stopRequested;
        private boolean finishing;

        private LaneClaim(TaskDefinition definition) {
            this.definition = definition;
        }

        private void checkpoint() {
            if (stopRequested) {
                throw new TaskStoppedException();
            }
        }
    }

    public static final class TaskStoppedException extends CancellationException {
        private TaskStoppedException() {
            super(stoppedTaskMessage);
        }
    }

    private record ManualClaimAttempt(
            @Nullable LaneClaim claim,
            @Nullable String blockingTaskName,
            boolean shuttingDown
    ) {
    }

    private record DBTaskStore(EmagMirrorDB db) implements TaskStore {
        @Override
        public int registerTasks(List<String> taskNames) throws SQLException {
            return db.registerTasks(taskNames);
        }

        @Override
        public List<Task> getAllTasks() throws SQLException {
            return db.getAllTasks();
        }

        @Override
        public int startTask(String name) throws SQLException {
            return db.startTask(name);
        }

        @Override
        public int endTask(String name, String error) throws SQLException {
            return db.endTask(name, error);
        }

        @Override
        public int endTask(String name, Throwable error) throws SQLException {
            return db.endTask(name, error);
        }
    }
}

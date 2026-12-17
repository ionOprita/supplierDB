package ro.sellfluence.app;

import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredential;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;
import com.yubico.webauthn.exception.AssertionFailedException;
import io.javalin.Javalin;
import io.javalin.community.ssl.SslPlugin;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.rendering.template.JavalinJte;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.javalin.validation.Validator;
import org.jspecify.annotations.Nullable;
import ro.sellfluence.api.API;
import ro.sellfluence.api.MyCredentialRepo;
import ro.sellfluence.api.ProductPerformanceData.Period;
import ro.sellfluence.api.ProfitCalculatorOverrides;
import ro.sellfluence.api.ProfitCalculatorFbeTariffs;
import ro.sellfluence.api.ProfitCalculatorSettings;
import ro.sellfluence.api.ProfitCalculatorSharedSettings;
import ro.sellfluence.api.ProfitCalculatorSimulation;
import ro.sellfluence.api.WebAuthnServer;
import ro.sellfluence.apphelper.ACME;
import ro.sellfluence.apphelper.BackgroundJob;
import ro.sellfluence.db.AdsReportPeriod;
import ro.sellfluence.db.Brand;
import ro.sellfluence.db.CategoryDataTable.CategoryColumn;
import ro.sellfluence.db.CategoryDataTable.CategoryInfo;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.EmployeeDataTable.EmployeeColumn;
import ro.sellfluence.db.EmployeeDataTable.EmployeeInfo;
import ro.sellfluence.db.GMVDashboardTable.UnsupportedCurrencyException;
import ro.sellfluence.db.MikiReports;
import ro.sellfluence.db.PassKey;
import ro.sellfluence.db.PassKey.User;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.db.ProfitCalculatorFbeTariffTable.ConflictException;
import ro.sellfluence.db.ProfitCalculatorSettingsTable;
import ro.sellfluence.db.ProfitCalculatorTable.OverrideConflictException;
import ro.sellfluence.db.SystemUsage;
import ro.sellfluence.db.Vendor;
import ro.sellfluence.support.Arguments;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.UserPassword;
import ro.sellfluence.emagapi.EmagAccounts;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static io.javalin.http.HttpStatus.FORBIDDEN;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.SEVERE;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.apphelper.Defaults.databaseOptionName;
import static ro.sellfluence.apphelper.Defaults.defaultDatabase;
import static ro.sellfluence.db.PassKey.Role.admin;
import static ro.sellfluence.db.PassKey.Role.nobody;
import static ro.sellfluence.db.PassKey.Role.user;
import static ro.sellfluence.support.UsefulMethods.homeDirectory;

/**
 * Server for the EmagMirror app.
 */
public class Server {
    private static final boolean withoutAuthenticationAndTotalyUnsafe = false;
    private static final Path certsDir = homeDirectory().resolve("Secrets").resolve("Certs");
    private static final String productionHostName = "server.sellfusion.ro";
    private static final String tlsKeystorePathConfigName = "TLS_KEYSTORE_PATH";
    private static final String tlsKeystorePasswordConfigName = "TLS_KEYSTORE_PASSWORD";
    private static final String tlsKeystorePasswordFileConfigName = "TLS_KEYSTORE_PASSWORD_FILE";
    private static final String logDirectoryConfigName = "LOG_DIRECTORY";
    private static final ObjectMapper mapper = (new ObjectMapper());
    private static final AtomicBoolean serverShutdownRequested = new AtomicBoolean(false);
    private static final User unsafeUser = new User("unsafe-without-authentication", admin);
    private static final Set<String> MULTILINE_PRODUCT_FIELDS = Set.of(
            "emagTitle",
            "otherComments",
            "reviewCaller"
    );
    private static final List<ProductFormField> PRODUCT_FORM_FIELDS = buildProductFormFields();
    private static final List<ProductFormField> PRODUCT_TABLE_FIELDS = buildProductTableFields(PRODUCT_FORM_FIELDS);
    private static final Set<String> MULTILINE_EMPLOYEE_FIELDS = Set.of(
            "updated_sections",
            "cv_and_references",
            "family_doctor_medical_certificate",
            "dependents_declaration",
            "contribution_stage_certificate",
            "health_insurance_house_declaration",
            "work_safety_training_file",
            "equipment_handover_minutes",
            "gift_or_documents_address",
            "computer_equipment",
            "shipped_products",
            "bank_details",
            "working_document_link"
    );
    private static final List<EmployeeFormField> EMPLOYEE_TABLE_FIELDS = buildEmployeeTableFields();
    private static final List<CategoryFormField> CATEGORY_TABLE_FIELDS = buildCategoryTableFields();

    public record ProductTableRow(
            String productCode,
            String vendorName,
            Map<String, String> values
    ) {
    }

    public record ProductFormField(
            String name,
            String label,
            String inputType,
            boolean required
    ) {
    }

    public record ProductSaveRequest(List<ProductSaveRow> rows) {
    }

    public record ProductSaveRow(
            String mode,
            String productCode,
            Map<String, String> values
    ) {
    }

    public record ProductSaveResponse(String message, int inserted, int updated) {
    }

    public record ProductSaveError(String error) {
    }

    public record EmployeeTableRow(
            int sourceRowNumber,
            String fullName,
            String company,
            String department,
            Map<String, String> values
    ) {
    }

    public record EmployeeFormField(
            String name,
            String label,
            String inputType,
            boolean required
    ) {
    }

    public record EmployeeSaveRequest(List<EmployeeSaveRow> rows) {
    }

    public record EmployeeSaveRow(
            String mode,
            String sourceRowNumber,
            Map<String, String> values
    ) {
    }

    public record EmployeeSaveResponse(String message, int inserted, int updated) {
    }

    public record EmployeeSaveError(String error) {
    }

    public record CategoryTableRow(
            int sourceRowNumber,
            String subcategoryCountry,
            String bigCategory,
            String division,
            Map<String, String> values
    ) {
    }

    public record CategoryFormField(
            String name,
            String label,
            String inputType,
            boolean required
    ) {
    }

    public record CategorySaveRequest(List<CategorySaveRow> rows) {
    }

    public record CategorySaveRow(
            String mode,
            String sourceRowNumber,
            Map<String, String> values
    ) {
    }

    public record CategorySaveResponse(String message, int inserted, int updated) {
    }

    public record CategorySaveError(String error) {
    }

    public record TaskSchedulerStatus(
            List<BackgroundJob.LaneStatus> lanes,
            List<String> stoppableTaskNames,
            List<String> stoppingTaskNames
    ) {
    }

    public record TaskRunResponse(
            String code,
            String message,
            String taskName,
            @Nullable String blockingTaskName
    ) {
    }

    private static void configure(JavalinConfig config, int securePort, TlsKeystoreConfig keystore) {
        configureSsl(config, securePort, keystore);
        config.requestLogger.http((ctx, elapsedMs) -> {
            int status = ctx.statusCode();
            if (status >= 400) {
                logger.log(status >= 500 ? SEVERE : WARNING,
                        "HTTP {0} {1} ({2} ms)",
                        new Object[]{status, ctx.fullUrl(), elapsedMs});
            }
        });
        config.fileRenderer(new JavalinJte(createJteEngine()));
        config.http.defaultContentType = "application/json";
        config.staticFiles.add("/static");
        config.validation.register(YearMonth.class, YearMonth::parse);
    }

    private record TlsKeystoreConfig(Path path, String password) {
    }

    private static void configureSsl(JavalinConfig config, int securePort, TlsKeystoreConfig keystore) {
        config.registerPlugin(new SslPlugin(ssl -> {
            logger.log(INFO, "Using TLS keystore {0} on port {1}.",
                    new Object[]{keystore.path(), securePort});
            ssl.keystoreFromPath(keystore.path().toString(), keystore.password());
            ssl.securePort = securePort;
            ssl.secure = true;
            ssl.insecure = false;
        }));
    }

    private static TlsKeystoreConfig loadTlsKeystoreConfig() {
        Map<Path, Boolean> candidates = new LinkedHashMap<>();

        configuredPath(tlsKeystorePathConfigName).ifPresent(path -> candidates.put(path, true));
        candidates.putIfAbsent(certsDir.resolve(productionHostName + ".pfx"), false);
        candidates.putIfAbsent(certsDir.resolve(productionHostName + ".p12"), false);
        candidates.putIfAbsent(certsDir.resolve("localhost.p12"), false);

        for (Map.Entry<Path, Boolean> candidate : candidates.entrySet()) {
            Path keystorePath = candidate.getKey();
            if (!Files.isRegularFile(keystorePath)) {
                if (candidate.getValue()) {
                    logger.log(WARNING, "{0} points to {1}, but that file does not exist yet.",
                            new Object[]{tlsKeystorePathConfigName, keystorePath});
                }
                continue;
            }

            return new TlsKeystoreConfig(keystorePath, readKeystorePassword(keystorePath));
        }

        return null;
    }

    private static String readKeystorePassword(Path keystorePath) {
        String password = configValue(tlsKeystorePasswordConfigName);
        if (password != null) {
            return password;
        }

        Path passwordFile = configuredPath(tlsKeystorePasswordFileConfigName)
                .orElse(defaultPasswordFileFor(keystorePath));
        if (!Files.isRegularFile(passwordFile)) {
            logger.log(WARNING, "No TLS password file found at {0}; trying an empty keystore password.", passwordFile);
            return "";
        }

        try {
            return Files.readString(passwordFile).trim();
        } catch (IOException e) {
            throw new RuntimeException("Could not read TLS keystore password file " + passwordFile, e);
        }
    }

    private static Path defaultPasswordFileFor(Path keystorePath) {
        String fileName = keystorePath.getFileName().toString();
        int extensionIndex = fileName.lastIndexOf('.');
        String passwordFileName = extensionIndex > 0
                ? fileName.substring(0, extensionIndex) + ".pw"
                : fileName + ".pw";
        Path parent = keystorePath.getParent();
        return parent == null ? Paths.get(passwordFileName) : parent.resolve(passwordFileName);
    }

    private static java.util.Optional<Path> configuredPath(String name) {
        String value = configValue(name);
        if (value == null) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(Paths.get(value));
    }

    private static String configValue(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            value = System.getenv(name);
        }
        return value == null || value.isBlank() ? null : value;
    }

    private static void configureRoutes(JavalinDefaultRoutingApi app,
                                        EmagMirrorDB mirrorDB,
                                        API api,
                                        RelyingParty rp,
                                        BackgroundJob backgroundJob) {
        if (withoutAuthenticationAndTotalyUnsafe) {
            logger.log(WARNING, "withoutAuthenticationAndTotalyUnsafe=true. Authentication and role checks are disabled.");
            app.get("/", ctx -> ctx.redirect("/private/overview"));
            app.get("/index.html", ctx -> ctx.redirect("/private/overview"));
        }

        configureAPI(app, api, backgroundJob);
        StockImportRoutes.register(app, mirrorDB.stockImports());
        StockCategoryRoutes.register(app, mirrorDB.stockCategories());
        configurePasskey(app, mirrorDB, rp);

        app.before("/private/*", ctx -> checkRole(ctx, user));
        app.get("/private/products", ctx -> renderProductsPage(ctx, mirrorDB));
        app.get("/private/gmv", ctx -> renderGMVPage(ctx, mirrorDB));
        app.get("/private/employees", ctx -> renderEmployeesPage(ctx, mirrorDB));
        app.get("/private/rapoarte-miki", ctx -> renderMikiReports(ctx, mirrorDB));
        app.get("/private/tasks/market-reports", ctx -> {
            var currentUser = resolveCurrentUser(ctx);
            if (currentUser == null) return;
            int pageSize = 25;
            int page = ctx.queryParamAsClass("page", Integer.class)
                    .check(n -> n > 0 && n < Integer.MAX_VALUE / pageSize, "Invalid page").getOrDefault(1);
            ctx.header("Cache-Control", "no-store");
            ctx.render("tasks/market-reports.jte", Map.of(
                    "userName", currentUser.username(), "userRole", currentUser.role().name(),
                    "pageTitle", "Rezultate import rapoarte de piață eMAG", "page", page,
                    "report", mirrorDB.marketReportDiagnostics((page - 1) * pageSize, pageSize)));
        });
        app.post("/private/employees/save", ctx -> saveEmployeeTableChanges(ctx, mirrorDB));
        app.get("/private/categories", ctx -> renderCategoriesPage(ctx, mirrorDB));
        app.post("/private/categories/save", ctx -> saveCategoryTableChanges(ctx, mirrorDB));
        app.get("/private/products/edit", ctx -> renderEditProductPage(ctx, mirrorDB, ctx.queryParam("productCode"), null, null));
        app.post("/private/products/update", ctx -> updateProduct(ctx, mirrorDB));
        app.get("/private/products/new", ctx -> renderNewProductPage(ctx, mirrorDB, null, null));
        app.post("/private/products/insert", ctx -> insertProduct(ctx, mirrorDB));
        app.post("/private/products/save", ctx -> saveProductTableChanges(ctx, mirrorDB));
        app.get("/private/{page}", ctx -> renderPage(ctx, mirrorDB, ctx.pathParam("page")));

        app.before("/admin/*", ctx -> checkRole(ctx, admin));
        app.get("/admin/db-explorer", ctx -> ctx.redirect("/admin/db-explorer/products"));
        app.get("/admin/db-explorer/{subPage}", ctx -> renderDBExplorerSubPage(ctx, mirrorDB, ctx.pathParam("subPage")));
        app.post("/admin/db-explorer/brands", ctx -> insertBrand(ctx, mirrorDB));
        app.post("/admin/db-explorer/brands/{brandId}/delete", ctx -> deleteBrand(ctx, mirrorDB));
        configureAdminStopRoutes(app, mirrorDB, rp, backgroundJob);
        app.post("/admin/tasks/{taskName}/run", ctx -> {
            var taskName = ctx.pathParam("taskName");
            var currentUser = resolveCurrentUser(ctx);
            if (currentUser == null || currentUser.role() != admin) {
                ctx.status(FORBIDDEN).json(new TaskRunResponse(
                        "FORBIDDEN",
                        "Your session has expired or you are not allowed to run tasks. Please sign in again.",
                        taskName,
                        null
                ));
                return;
            }
            var runResult = backgroundJob.requestRun(taskName);
            switch (runResult.status()) {
                case ACCEPTED -> ctx.status(202).json(new TaskRunResponse(
                        "ACCEPTED",
                        "Task \"" + taskName + "\" was accepted and will start shortly.",
                        taskName,
                        null
                ));
                case BUSY -> ctx.status(409).json(new TaskRunResponse(
                        "BUSY",
                        "Task \"" + runResult.blockingTaskName()
                                + "\" is already running or starting. Wait for it to finish before starting another task in the same lane.",
                        taskName,
                        runResult.blockingTaskName()
                ));
                case UNKNOWN_TASK -> ctx.status(404).json(new TaskRunResponse(
                        "UNKNOWN_TASK",
                        "Unknown task: " + taskName,
                        taskName,
                        null
                ));
                case SHUTTING_DOWN -> ctx.status(503).json(new TaskRunResponse(
                        "SHUTTING_DOWN",
                        "The task scheduler is shutting down.",
                        taskName,
                        null
                ));
            }
        });
        app.post("/admin/tasks/pause-all", ctx -> {
            if (requireAdmin(ctx) == null) {
                return;
            }
            backgroundJob.pauseAllTasks();
            ctx.status(204);
        });
        app.post("/admin/tasks/resume-all", ctx -> {
            if (requireAdmin(ctx) == null) {
                return;
            }
            backgroundJob.resumeAllTasks();
            ctx.status(204);
        });
        app.post("/admin/tasks/{taskName}/pause", ctx -> setTaskPaused(ctx, backgroundJob, true));
        app.post("/admin/tasks/{taskName}/resume", ctx -> setTaskPaused(ctx, backgroundJob, false));
        app.post("/admin/tasks/{taskName}/stop", ctx -> stopTask(ctx, backgroundJob));
        ServerLogFiles supervisorLogFiles = new ServerLogFiles(serverLogDirectory());
        ServerLogFiles applicationLogFiles = new ServerLogFiles(Logs.logPath);
        app.get("/admin/logs", ctx -> renderLogsPage(ctx, supervisorLogFiles, applicationLogFiles));
        app.get("/admin/logs/view", ctx -> serveLogFile(
                ctx,
                supervisorLogFiles,
                applicationLogFiles,
                false
        ));
        app.get("/admin/logs/download", ctx -> serveLogFile(
                ctx,
                supervisorLogFiles,
                applicationLogFiles,
                true
        ));
        configureThreadDumpRoutes(app);
        configureSystemUsageRoutes(app, mirrorDB::getSystemUsage, Clock.systemUTC());
        configureDeveloperDocsRoutes(app, new DeveloperDocs(Path.of("doc")));
        app.get("/admin/{page}", ctx -> renderPage(ctx, mirrorDB, ctx.pathParam("page")));
        app.post("/admin/users/{userId}/role", ctx -> changeUserRole(ctx, mirrorDB));
        app.post("/admin/users/{userId}/delete", ctx -> deleteUser(ctx, mirrorDB));

        app.before("/public/*", ctx -> checkRole(ctx, nobody));
        app.before("/static/*", ctx -> checkRole(ctx, null));

        app.get("/welcome.html", ctx -> renderPage(ctx, mirrorDB, "welcome"));
        app.get("/health", ctx -> serveHealth(ctx, serverShutdownRequested.get()));
        app.post("/logout", ctx -> {
            ctx.req().getSession().invalidate();
            ctx.redirect("/");
        });
    }

    static void serveHealth(Context ctx, boolean shutdownRequested) {
        ctx.header("Cache-Control", "no-store")
                .status(shutdownRequested ? 503 : 200)
                .result(shutdownRequested ? "stopping" : "ok");
    }

    static void configureThreadDumpRoutes(JavalinDefaultRoutingApi app) {
        app.get("/admin/thread-dump", Server::renderThreadDumpPage);
        app.get("/admin/thread-dump/snapshot", Server::serveThreadDump);
    }

    @FunctionalInterface
    interface SystemUsageReader {
        SystemUsage.Report read(Instant from, Instant to) throws SQLException;
    }

    static void configureSystemUsageRoutes(JavalinDefaultRoutingApi app, SystemUsageReader usage, Clock clock) {
        app.get("/admin/usage", ctx -> {
            setPrivateFileResponseHeaders(ctx);
            var currentUser = requireAdmin(ctx);
            if (currentUser == null) return;
            ctx.render("usage.jte", Map.of(
                    "userName", currentUser.username(),
                    "userRole", currentUser.role().name(),
                    "pageTitle", "Usage"
            ));
        });
        app.get("/admin/usage/history", ctx -> {
            setPrivateFileResponseHeaders(ctx);
            if (requireAdmin(ctx) == null) return;
            var requestedRange = ctx.queryParam("range");
            var duration = switch (requestedRange == null ? "7d" : requestedRange) {
                case "24h" -> Duration.ofHours(24);
                case "7d" -> Duration.ofDays(7);
                case "30d" -> Duration.ofDays(30);
                default -> null;
            };
            if (duration == null) {
                ctx.status(400).json(Map.of("error", "Choose the last 24 hours, 7 days, or 30 days."));
                return;
            }
            var to = clock.instant();
            var from = to.minus(duration);
            try {
                var report = usage.read(from, to);
                ctx.json(Map.of("from", from.toString(), "to", to.toString(),
                        "latest", report.latest(), "samples", report.samples()));
            } catch (SQLException e) {
                logger.log(SEVERE, "Failed to load system usage.", e);
                ctx.status(500).json(Map.of("error", "Could not load usage history."));
            }
        });
    }

    static void configureDeveloperDocsRoutes(JavalinDefaultRoutingApi app, DeveloperDocs docs) {
        app.get(DeveloperDocs.ROUTE, ctx -> renderDeveloperDocs(ctx, docs, null));
        app.get(DeveloperDocs.ROUTE + "/{filename}", ctx -> renderDeveloperDocs(ctx, docs, ctx.pathParam("filename")));
    }

    private static void renderDeveloperDocs(Context ctx, DeveloperDocs docs, @Nullable String filename) {
        setPrivateFileResponseHeaders(ctx);
        var currentUser = requireAdmin(ctx);
        if (currentUser == null) {
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        try {
            if (filename == null) {
                model.put("pageTitle", "Developer Docs");
                model.put("documents", docs.list());
            } else {
                var page = docs.read(filename);
                model.put("pageTitle", page.title());
                model.put("article", page.article());
                model.put("showPageTitle", !page.hasTitleHeading());
            }
            ctx.render("developer-docs.jte", model);
        } catch (NoSuchFileException e) {
            ctx.status(404).contentType("text/plain; charset=UTF-8").result("Documentation not found.");
        } catch (IOException e) {
            logger.log(WARNING, "Failed to read developer documentation.", e);
            ctx.status(500).contentType("text/plain; charset=UTF-8").result("Could not read the documentation.");
        }
    }

    private static void renderThreadDumpPage(Context ctx) {
        setPrivateFileResponseHeaders(ctx);
        var currentUser = requireAdmin(ctx);
        if (currentUser == null) {
            return;
        }
        ctx.render("thread-dump.jte", Map.of(
                "userName", currentUser.username(),
                "userRole", currentUser.role().name(),
                "pageTitle", "Thread Dump"
        ));
    }

    private static void serveThreadDump(Context ctx) {
        setPrivateFileResponseHeaders(ctx);
        if (requireAdmin(ctx) == null) {
            return;
        }
        try {
            ctx.json(ThreadDump.capture());
        } catch (RuntimeException e) {
            logger.log(WARNING, "Failed to capture a thread dump.", e);
            ctx.status(500).result("Failed to capture the thread dump. Please try again.");
        }
    }

    private static void setTaskPaused(Context ctx, BackgroundJob backgroundJob, boolean paused) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null || currentUser.role() != admin) {
            ctx.status(FORBIDDEN);
            return;
        }

        var taskName = ctx.pathParam("taskName");
        switch (backgroundJob.setTaskPaused(taskName, paused)) {
            case UPDATED -> ctx.status(204);
            case UNKNOWN_TASK -> ctx.status(404).result("Unknown task: " + taskName);
        }
    }

    private static void stopTask(Context ctx, BackgroundJob backgroundJob) {
        var taskName = ctx.pathParam("taskName");
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null || currentUser.role() != admin) {
            ctx.status(FORBIDDEN).json(new TaskRunResponse(
                    "FORBIDDEN", "Your session has expired or you are not allowed to stop tasks. Please sign in again.",
                    taskName, null
            ));
            return;
        }

        switch (backgroundJob.requestStop(taskName)) {
            case ACCEPTED -> ctx.status(202).json(new TaskRunResponse(
                    "ACCEPTED", "Stop requested for task \"" + taskName + "\".", taskName, null
            ));
            case NOT_RUNNING -> ctx.status(409).json(new TaskRunResponse(
                    "NOT_RUNNING", "Task \"" + taskName + "\" has no run that can be stopped.", taskName, null
            ));
            case UNKNOWN_TASK -> ctx.status(404).json(new TaskRunResponse(
                    "UNKNOWN_TASK", "Stop is unavailable for task \"" + taskName + "\".", taskName, null
            ));
        }
    }

    private static Path serverLogDirectory() {
        return ServerLogFiles.selectDirectory(
                configuredPath(logDirectoryConfigName).orElse(null),
                Paths.get(System.getProperty("java.io.tmpdir")),
                Paths.get(System.getProperty("user.dir")),
                Logs.logPath
        );
    }

    private static void renderLogsPage(Context ctx,
                                       ServerLogFiles supervisorLogFiles,
                                       ServerLogFiles applicationLogFiles) {
        User currentUser = requireAdmin(ctx);
        if (currentUser == null) {
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        model.put("pageTitle", "Server Logs");
        model.put("logSections", List.of(
                listLogSection(
                        "Application logs",
                        "Files written by Java logging under java.io.tmpdir/EmagDBLogs.",
                        "application",
                        applicationLogFiles
                ),
                listLogSection(
                        "Supervisor logs",
                        "Files written by the application supervisor.",
                        "supervisor",
                        supervisorLogFiles
                )
        ));

        setPrivateFileResponseHeaders(ctx);
        ctx.render("logs.jte", model);
    }

    private static ServerLogFiles.Section listLogSection(String title,
                                                         String description,
                                                         String source,
                                                         ServerLogFiles logFiles) {
        try {
            return new ServerLogFiles.Section(title, description, source, logFiles.list(), null);
        } catch (IOException e) {
            logger.log(SEVERE, "Failed to list the " + source + " log directory.", e);
            return new ServerLogFiles.Section(
                    title,
                    description,
                    source,
                    List.of(),
                    "The " + source + " log directory is unavailable."
            );
        }
    }

    private static void serveLogFile(Context ctx,
                                     ServerLogFiles supervisorLogFiles,
                                     ServerLogFiles applicationLogFiles,
                                     boolean download) {
        if (requireAdmin(ctx) == null) {
            return;
        }

        setPrivateFileResponseHeaders(ctx);
        try {
            ServerLogFiles logFiles = selectLogFiles(
                    ctx.queryParam("source"),
                    supervisorLogFiles,
                    applicationLogFiles
            );
            if (logFiles == null) {
                ctx.status(404).result("Log file not found.");
                return;
            }
            Path logFile = logFiles.resolve(ctx.queryParam("file"))
                    .orElseThrow(() -> new NoSuchFileException("Log file not found."));
            InputStream stream = Files.newInputStream(
                    logFile,
                    StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS
            );

            if (download) {
                ctx.contentType("application/octet-stream");
                ctx.header("Content-Disposition", ServerLogFiles.attachmentContentDisposition(logFile.getFileName().toString()));
            } else {
                ctx.contentType("text/plain; charset=UTF-8");
                ctx.header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; sandbox");
            }
            ctx.result(stream);
        } catch (NoSuchFileException | IllegalArgumentException e) {
            ctx.status(404).result("Log file not found.");
        } catch (IOException e) {
            logger.log(SEVERE, "Failed to stream a server log file.", e);
            ctx.status(500).result("Failed to read the log file.");
        }
    }

    private static ServerLogFiles selectLogFiles(String source,
                                                 ServerLogFiles supervisorLogFiles,
                                                 ServerLogFiles applicationLogFiles) {
        if (source == null || source.equals("supervisor")) {
            return supervisorLogFiles;
        }
        if (source.equals("application")) {
            return applicationLogFiles;
        }
        return null;
    }

    private static void setPrivateFileResponseHeaders(Context ctx) {
        ctx.header("Cache-Control", "no-store, private");
        ctx.header("X-Content-Type-Options", "nosniff");
    }

    private static final Logger logger = Logs.getFileLogger("Server", INFO, 10, 1_000_000);

    static void main(String[] args) throws Exception {
        var arguments = new Arguments(args);
        String publicHttpsOrigin = configValue("PUBLIC_HTTPS_ORIGIN");
        var keystore = loadTlsKeystoreConfig();
        if (keystore == null) {
            if (publicHttpsOrigin == null) throw new IllegalStateException("A TLS keystore is required to start the server");
            // SiteBunker's first certificate is issued through this listener before the packaged service restarts.
            var bootstrap = ACME.startAcmeListener(arguments, publicHttpsOrigin);
            Runtime.getRuntime().addShutdownHook(new Thread(bootstrap::stop));
            logger.info("Waiting for the first TLS certificate. The HTTP certificate listener is running.");
            return;
        }
        EmagMirrorDB mirrorDB = EmagMirrorDB.getEmagMirrorDB(arguments.getOption(databaseOptionName, defaultDatabase));
        mirrorDB.resetTasks();

        API api = new API(mirrorDB);

        String configNameSecurePort = "PORT_SECURE";
        int securePort = Integer.parseInt(System.getProperty(configNameSecurePort,
                System.getenv().getOrDefault(configNameSecurePort, arguments.getOption("secport", "8443"))));

        List<String> dashboardAliases = EmagAccounts.getOTPAccounts(mirrorDB).stream()
                .map(UserPassword::getAlias)
                .toList();
        ScheduledExecutorService dispatcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "BackgroundJob-Dispatcher");
            thread.setDaemon(true); // Don't prevent JVM shutdown
            return thread;
        });
        BackgroundJob backgroundJob = new BackgroundJob(
                mirrorDB,
                Clock.systemDefaultZone(),
                dashboardAliases
        );

        // Give administrators time to pause individual tasks before the first dispatcher cycle.
        dispatcher.scheduleWithFixedDelay(
                () -> performBackgroundWork(backgroundJob),
                5,
                1,
                TimeUnit.MINUTES
        );
        var importTrash = mirrorDB.stockImports().trash();
        dispatcher.scheduleWithFixedDelay(() -> {
            try {
                importTrash.purgeExpired();
            } catch (Exception e) {
                logger.log(SEVERE, "Failed to remove expired stock imports.", e);
            }
        }, 0, 1, TimeUnit.HOURS);

        var rp = WebAuthnServer.create(new MyCredentialRepo(mirrorDB));

        var app = Javalin.create(config -> {
            configure(config, securePort, keystore);
            configureRoutes(config.routes, mirrorDB, api, rp, backgroundJob);
        });

        app.start();
        Javalin acmeListener;
        try {
            acmeListener = ACME.startAcmeListener(arguments, publicHttpsOrigin);
        } catch (Exception e) {
            app.stop();
            throw e;
        }

        // Graceful shutdown
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            //logger.info("Shutting down...");
            dispatcher.shutdown();
            backgroundJob.shutdown();
            awaitTermination(dispatcher, "background-job dispatcher");
            acmeListener.stop();
            app.stop();
        }));
    }

    private static void configurePasskey(JavalinDefaultRoutingApi app, EmagMirrorDB mirrorDB, RelyingParty rp) {
        app.post("/webauthn/register/options", ctx -> {
            String username = ctx.queryParam("username");
            if (username == null || !username.matches("\\w+")) {
                ctx.status(400)
                        .result("Invalid username. Use letters, numbers and underscores only.");
                return;
            }
            username = username.toLowerCase();
            long userId = mirrorDB.insertUser(username).orElse(-1L);
            if (userId < 0) {
                ctx.status(400)
                        .result("User with this name %s already exists.".formatted(username));
                return;
            }
            // Load user fields for UserIdentity
            byte[] userHandle = mirrorDB.findUserHandleByUserID(userId);

            var userIdentity = UserIdentity.builder()
                    .name(username)
                    .displayName(username)
                    .id(new ByteArray(userHandle))
                    .build();

            var options = rp.startRegistration(StartRegistrationOptions.builder()
                    .user(userIdentity)
                    .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                            .residentKey(ResidentKeyRequirement.REQUIRED)              // passkey UX
                            .userVerification(UserVerificationRequirement.REQUIRED)   // biometrics/PIN
                            .build())
                    .build());

            // Persist the whole options JSON (expires in 5 minutes)
            String optionsJson = mapper.writeValueAsString(options);
            long rowId = mirrorDB.insertRegistrationOptions(userId, rp.getIdentity().getId(), rp.getOrigins().stream().findFirst().get(),
                    optionsJson, java.time.Instant.now().plusSeconds(300));
            // (If you split insert+attach, call attachRegistrationOptionsJson here)

            // Return JSON + a request id so we can look it up later
            var resultJson = mapper.writeValueAsString(new java.util.HashMap<>() {{
                put("requestId", rowId);
                put("publicKey", options);
            }});
            ctx.result(resultJson);
        });

        app.post("/webauthn/register/verify", ctx -> {
            long requestId = Long.parseLong(ctx.queryParam("requestId"));

            // Load saved options JSON
            String optionsJson = mirrorDB.findOptionsJson(requestId, "registration")
                    .orElseThrow(() -> new IllegalStateException("Registration options not found/expired"));

            // Parse browser JSON into Yubico PublicKeyCredential
            String credentialJson = ctx.body(); // raw JSON from fetch()
            var pkc = PublicKeyCredential.parseRegistrationResponseJson(credentialJson);

            // Re-hydrate the original options
            PublicKeyCredentialCreationOptions creationOptions =
                    mapper.readValue(optionsJson, PublicKeyCredentialCreationOptions.class);

            // Finish registration
            RegistrationResult result = rp.finishRegistration(FinishRegistrationOptions.builder()
                    .request(creationOptions)
                    .response(pkc)
                    .build());

            // Persist credential
            var credId = pkc.getId();                          // ByteArray
            var pubKey = result.getPublicKeyCose();            // ByteArray
            long signCount = result.getSignatureCount();

            // We need the userId bound to this options row:
            long userId = mirrorDB.findUser(requestId);

            mirrorDB.insertCredential(userId, credId, pubKey, signCount, /*label*/ "Passkey");
            mirrorDB.markUsed(requestId);

            ctx.status(204);
        });

        app.post("/webauthn/authenticate/options", ctx -> {
            String username = ctx.queryParam("username"); // optional
            if (username == null || !username.matches("\\w+")) {
                ctx.status(400)
                        .result("Invalid username. Use letters, numbers and underscores only.");
                return;
            }
            username = username.toLowerCase();
            var b = StartAssertionOptions.builder()
                    .userVerification(UserVerificationRequirement.REQUIRED);
            b.username(username); // username-first
            AssertionRequest request = rp.startAssertion(b.build());
            String requestJson = mapper.writeValueAsString(request);
            Long userId = mirrorDB.findUserIdByUsername(username).orElse(null);
            if (userId == null) {
                ctx.status(400)
                        .result("User %s not found.".formatted(username));
                return;
            }
            long rowId = mirrorDB.insertAssertionRequest(userId, rp.getIdentity().getId(), rp.getOrigins().stream().findFirst().get(),
                    requestJson, java.time.Instant.now().plusSeconds(300));
            var resultJson = mapper.writeValueAsString(new java.util.HashMap<>() {{
                put("requestId", rowId);
                put("publicKey", request.getPublicKeyCredentialRequestOptions());
            }});
            ctx.result(resultJson);
        });

        app.post("/webauthn/authenticate/verify", ctx -> {
            long requestId = Long.parseLong(ctx.queryParam("requestId"));

            String requestJson = mirrorDB.findOptionsJson(requestId, "authentication")
                    .orElseThrow(() -> new IllegalStateException("Assertion request not found/expired"));

            String assertionJson = ctx.body();

            // Parse browser JSON to Yubico credential
            var pkc = PublicKeyCredential.parseAssertionResponseJson(assertionJson);

            AssertionRequest assertionRequest =
                    mapper.readValue(requestJson, AssertionRequest.class);

            AssertionResult result = rp.finishAssertion(FinishAssertionOptions.builder()
                    .request(assertionRequest)
                    .response(pkc)
                    .build());

            if (!result.isSuccess()) {
                ctx.status(401);
                return;
            }

            // Update signCount and last_used_at
            mirrorDB.updateSignCountAndLastUsed(result.getCredential().getCredentialId(), result.getSignatureCount());
            mirrorDB.markUsed(requestId);

            // Start session/JWT
            var session = ctx.req().getSession(true);
            var uid = result.getCredential().getUserHandle();
            if (uid.isEmpty()) {
                ctx.redirect("/");
            }
            var userOpt = mirrorDB.getUserForUserHandle(uid);
            if (userOpt.isEmpty()) {
                ctx.redirect("/");
            } else {
                session.setAttribute("uid", uid); // or store your app user id
                session.setAttribute("user", userOpt.get());
                ctx.status(204);
            }
        });
    }

    static void configureAdminStopRoutes(JavalinDefaultRoutingApi app, EmagMirrorDB mirrorDB,
                                         RelyingParty rp, BackgroundJob backgroundJob) {
        app.post("/admin/server-stop/options", ctx -> startAdminAssertion(ctx, mirrorDB, rp, AdminPasskeyAction.SERVER_STOP));
        app.post("/admin/server-stop/verify", ctx -> {
            var administrator = verifyAdminAssertion(ctx, mirrorDB, rp, AdminPasskeyAction.SERVER_STOP);
            if (administrator != null) {
                scheduleServerShutdown(administrator.username());
                ctx.status(202).json(Map.of("message", "Server shutdown requested. The run script should restart it shortly."));
            }
        });
        app.post("/admin/tasks/stop-all/options", ctx -> startAdminAssertion(ctx, mirrorDB, rp, AdminPasskeyAction.STOP_ALL_TASKS));
        app.post("/admin/tasks/stop-all/verify", ctx -> {
            var administrator = verifyAdminAssertion(ctx, mirrorDB, rp, AdminPasskeyAction.STOP_ALL_TASKS);
            if (administrator != null) {
                int count = backgroundJob.requestStopAll();
                logger.log(INFO, "Admin {0} requested a bulk task stop. Newly signaled tasks: {1}.",
                        new Object[]{administrator.username(), count});
                var message = switch (count) {
                    case 0 -> "No additional tasks needed a stop request.";
                    case 1 -> "Stop requested for 1 task.";
                    default -> "Stop requested for %d tasks.".formatted(count);
                };
                ctx.json(Map.of("message", message, "requestedCount", count));
            }
        });
    }

    private enum AdminPasskeyAction {
        SERVER_STOP("server-stop", "Server shutdown"),
        STOP_ALL_TASKS("stop-all-tasks", "Stopping all tasks");

        private final String purpose;
        private final String description;

        AdminPasskeyAction(String purpose, String description) {
            this.purpose = purpose;
            this.description = description;
        }
    }

    private static @Nullable User requirePasskeyAdmin(Context ctx, AdminPasskeyAction action) {
        ctx.header("Cache-Control", "no-store");
        if (withoutAuthenticationAndTotalyUnsafe) {
            ctx.status(FORBIDDEN).result(action.description + " requires passkey authentication.");
            return null;
        }
        return requireAdmin(ctx);
    }

    private static void startAdminAssertion(Context ctx, EmagMirrorDB mirrorDB, RelyingParty rp,
                                            AdminPasskeyAction action) {
        var currentUser = requirePasskeyAdmin(ctx, action);
        if (currentUser == null) return;

        try {
            String username = currentUser.username().toLowerCase();
            Long userId = mirrorDB.findUserIdByUsername(username).orElse(null);
            if (userId == null) {
                ctx.status(401).result("Current user was not found.");
                return;
            }

            AssertionRequest request = rp.startAssertion(StartAssertionOptions.builder()
                    .username(username)
                    .userVerification(UserVerificationRequirement.REQUIRED)
                    .build());
            String requestJson = mapper.writeValueAsString(request);
            long rowId = mirrorDB.insertAdminAssertionRequest(userId, rp.getIdentity().getId(),
                    rp.getOrigins().stream().findFirst().get(), requestJson, java.time.Instant.now().plusSeconds(300),
                    action.purpose);
            ctx.contentType("application/json").result(mapper.writeValueAsString(Map.of(
                    "requestId", rowId,
                    "publicKey", request.getPublicKeyCredentialRequestOptions()
            )));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to create passkey challenge for " + action.purpose, e);
            ctx.status(500).result("Could not create passkey challenge.");
        }
    }

    private static @Nullable User verifyAdminAssertion(Context ctx, EmagMirrorDB mirrorDB, RelyingParty rp,
                                                        AdminPasskeyAction action) {
        var currentUser = requirePasskeyAdmin(ctx, action);
        if (currentUser == null) return null;

        final long requestId;
        try {
            requestId = Long.parseLong(ctx.queryParam("requestId"));
        } catch (NumberFormatException e) {
            ctx.status(400).result("Invalid passkey request id.");
            return null;
        }

        try {
            Long currentUserId = mirrorDB.findUserIdByUsername(currentUser.username().toLowerCase()).orElse(null);
            if (currentUserId == null) {
                ctx.status(FORBIDDEN);
                return null;
            }

            String requestJson = mirrorDB.findAdminAssertionRequest(requestId, currentUserId, action.purpose)
                    .orElse(null);
            if (requestJson == null) {
                ctx.status(400).result("Passkey challenge is unavailable or expired.");
                return null;
            }
            var pkc = PublicKeyCredential.parseAssertionResponseJson(ctx.body());
            AssertionRequest assertionRequest = mapper.readValue(requestJson, AssertionRequest.class);

            AssertionResult result = rp.finishAssertion(FinishAssertionOptions.builder()
                    .request(assertionRequest)
                    .response(pkc)
                    .build());

            if (!result.isSuccess()) {
                ctx.status(401).result("Passkey verification failed.");
                return null;
            }

            var verifiedUser = mirrorDB.getUserForUserHandle(result.getCredential().getUserHandle()).orElse(null);
            if (verifiedUser == null || !verifiedUser.username().equals(currentUser.username()) || verifiedUser.role() != admin) {
                ctx.status(FORBIDDEN);
                return null;
            }

            if (!mirrorDB.consumeAdminAssertionRequest(requestId, currentUserId, action.purpose)) {
                ctx.status(400).result("Passkey challenge is unavailable or expired.");
                return null;
            }
            mirrorDB.updateSignCountAndLastUsed(result.getCredential().getCredentialId(), result.getSignatureCount());
            return currentUser;
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to verify passkey challenge for " + action.purpose, e);
            ctx.status(500).result("Could not verify passkey challenge.");
        } catch (IOException e) {
            ctx.status(400).result("Invalid passkey response.");
        } catch (AssertionFailedException e) {
            ctx.status(401).result("Passkey verification failed.");
        } catch (IllegalStateException e) {
            ctx.status(400).result(e.getMessage());
        }
        return null;
    }

    private static void scheduleServerShutdown(String username) {
        if (!serverShutdownRequested.compareAndSet(false, true)) {
            return;
        }

        logger.log(WARNING, "Admin {0} requested server shutdown.", username);
        Thread shutdownThread = new Thread(() -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            System.exit(0);
        }, "AdminServerStop");
        shutdownThread.setDaemon(false);
        shutdownThread.start();
    }

    private static void configureAPI(JavalinDefaultRoutingApi app, API api, BackgroundJob backgroundJob) {
        app.before("/app/*", ctx -> checkRole(ctx, user)); // TODO: Need to protect admin calls
        app.get("/app/overview", ctx -> serveOverview(ctx, api));
        app.get("/app/gmvDashboard", ctx -> serveGMVDashboard(ctx, api));
        app.get("/app/gmvForPeriod", ctx -> computeGMVForPeriod(ctx, api));
        app.get("/app/productVisits", ctx -> serveProductVisits(ctx, api));
        app.get("/app/profitCalculatorOptions", ctx -> {
            try {
                ctx.json(api.getProfitCalculatorOptions());
            } catch (SQLException e) {
                logger.log(SEVERE, "Failed to load profit calculator options.", e);
                ctx.status(500).json(Map.of("error", "Database error"));
            }
        });
        app.get("/app/profitCalculatorCategory", ctx -> {
            ctx.header("Cache-Control", "no-store");
            final ProfitCalculatorCategoryRequest request;
            try {
                request = parseProfitCalculatorCategoryRequest(ctx.queryParam("vendorGroup"), ctx.queryParam("category"));
            } catch (IllegalArgumentException e) {
                ctx.status(400).json(Map.of("error", e.getMessage()));
                return;
            }
            try {
                ctx.json(api.getProfitCalculatorCategory(request.vendorGroup(), request.category()));
            } catch (SQLException e) {
                logger.log(SEVERE, "Failed to load profit calculator products.", e);
                ctx.status(500).json(Map.of("error", "Database error"));
            }
        });
        app.post("/app/profitCalculatorPreview", ctx -> serveProfitCalculatorOverrides(ctx, api, false));
        app.post("/app/profitCalculatorOverrides", ctx -> serveProfitCalculatorOverrides(ctx, api, true));
        app.get("/app/profitCalculatorFbeTariffs", ctx -> serveProfitCalculatorFbeTariffs(ctx, api, false));
        app.post("/app/profitCalculatorFbeTariffs", ctx -> serveProfitCalculatorFbeTariffs(ctx, api, true));
        app.get("/app/profitCalculatorSettings", ctx -> serveProfitCalculatorSettings(ctx, api, false));
        app.post("/app/profitCalculatorSettings", ctx -> serveProfitCalculatorSettings(ctx, api, true));
        app.get("/app/profitCalculatorSharedSettings", ctx -> serveProfitCalculatorSharedSettings(ctx, api, false));
        app.post("/app/profitCalculatorSharedSettings", ctx -> serveProfitCalculatorSharedSettings(ctx, api, true));
        app.get("/app/profitCalculatorSimulation", ctx -> serveProfitCalculatorSimulation(ctx, api, false));
        app.post("/app/profitCalculatorSimulation", ctx -> serveProfitCalculatorSimulation(ctx, api, true));
        app.get("/app/productPerformanceOptions", ctx -> {
            try {
                ctx.json(api.getProductPerformanceOptions());
            } catch (SQLException e) {
                logger.log(SEVERE, "Failed to load product performance options.", e);
                ctx.status(500).json(Map.of("error", "Database error"));
            }
        });
        app.get("/app/productPerformance", ctx -> {
            final ProductPerformanceRequest request;
            try {
                request = parseProductPerformanceRequest(ctx.queryParam("vendorId"), ctx.queryParam("productCode"),
                        ctx.queryParam("period"));
            } catch (IllegalArgumentException e) {
                ctx.status(400).json(Map.of("error", e.getMessage()));
                return;
            }
            try {
                var response = api.getProductPerformance(request.vendorId(), request.productCode(), request.period());
                if (response.isEmpty()) {
                    ctx.status(404).json(Map.of("error", "Product not found for the selected vendor"));
                } else {
                    ctx.json(response.get());
                }
            } catch (SQLException e) {
                logger.log(SEVERE, "Failed to load product performance.", e);
                ctx.status(500).json(Map.of("error", "Database error"));
            }
        });
        app.get("/app/products", ctx -> {
            String json = api.getProducts();
            if (json == null) {
                ctx.status(500).result("""
                        {"error":"Database error"}""");
            } else {
                ctx.contentType("application/json").result(json);
            }
        });

        app.get("/app/adsVendors", ctx -> {
            var vendors = api.getAdsVendors();
            if (vendors == null) {
                ctx.status(500).json(Map.of("error", "Database error"));
            } else {
                ctx.json(vendors);
            }
        });

        app.get("/app/adsCampaignDates", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var dates = api.getAdsCampaignReportDates(vendorId);
            if (dates == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(dates);
            }
        });

        app.get("/app/adsCampaigns", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var reportPeriod = parseAdsReportPeriod(ctx);
            if (reportPeriod == null) {
                return;
            }
            var campaigns = api.getAdsCampaigns(vendorId, reportPeriod);
            if (campaigns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(campaigns);
            }
        });

        app.get("/app/adsAdsetDates", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var campaignId = parseIntOrNull(ctx.queryParam("campaignId"));
            if (campaignId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing campaignId\"}");
                return;
            }
            var dates = api.getAdsAdsetReportDates(vendorId, campaignId);
            if (dates == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(dates);
            }
        });

        app.get("/app/adsAdsets", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var campaignId = parseIntOrNull(ctx.queryParam("campaignId"));
            if (campaignId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing campaignId\"}");
                return;
            }
            var reportPeriod = parseAdsReportPeriod(ctx);
            if (reportPeriod == null) {
                return;
            }
            var adsets = api.getAdsAdsets(vendorId, campaignId, reportPeriod);
            if (adsets == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(adsets);
            }
        });

        app.get("/app/adsSearchPhrases", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var campaignId = parseIntOrNull(ctx.queryParam("campaignId"));
            var adsetId = parseIntOrNull(ctx.queryParam("adsetId"));
            if (campaignId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing campaignId\"}");
                return;
            }
            if (adsetId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing adsetId\"}");
                return;
            }
            var reportPeriod = parseAdsReportPeriod(ctx);
            if (reportPeriod == null) {
                return;
            }
            var phrases = api.getAdsSearchPhrases(vendorId, campaignId, adsetId, reportPeriod);
            if (phrases == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(phrases);
            }
        });

        app.get("/app/adsTargetedProducts", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var campaignId = parseIntOrNull(ctx.queryParam("campaignId"));
            var adsetId = parseIntOrNull(ctx.queryParam("adsetId"));
            if (campaignId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing campaignId\"}");
                return;
            }
            if (adsetId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing adsetId\"}");
                return;
            }
            var reportPeriod = parseAdsReportPeriod(ctx);
            if (reportPeriod == null) {
                return;
            }
            var products = api.getAdsTargetedProducts(vendorId, campaignId, adsetId, reportPeriod);
            if (products == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(products);
            }
        });

        app.get("/app/adsKeywords", ctx -> {
            var vendorId = parseAdsVendorId(ctx);
            if (vendorId == null) {
                return;
            }
            var campaignId = parseIntOrNull(ctx.queryParam("campaignId"));
            var adsetId = parseIntOrNull(ctx.queryParam("adsetId"));
            if (campaignId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing campaignId\"}");
                return;
            }
            if (adsetId == null) {
                ctx.status(400).result("{\"error\":\"Invalid or missing adsetId\"}");
                return;
            }
            var reportPeriod = parseAdsReportPeriod(ctx);
            if (reportPeriod == null) {
                return;
            }
            var keywords = api.getAdsKeywords(vendorId, campaignId, adsetId, reportPeriod);
            if (keywords == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(keywords);
            }
        });

        app.get("/app/rrr/{id}", ctx -> {
            String id = ctx.pathParam("id");
            var rrr = api.getRRR(id);
            if (rrr == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(rrr);
            }
        });

        app.get("/app/rrr-smoothed/{id}", ctx -> {
            String id = ctx.pathParam("id");
            var rrr = api.getCohortSmoothedRRR(id);
            if (rrr == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(rrr);
            }
        });

        app.get("/app/orders/{id}", ctx -> {
            String id = ctx.pathParam("id");
            var orders = api.getOrders(id);
            if (orders == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(orders);
            }
        });

        app.get("/app/storno/{id}", ctx -> {
            String id = ctx.pathParam("id");
            var storno = api.getStorno(id);
            if (storno == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(storno);
            }
        });

        app.get("/app/returns/{id}", ctx -> {
            String id = ctx.pathParam("id");
            var returns = api.getReturns(id);
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });

        app.get("/app/orderTable", ctx -> {
            var returns = api.getOrdersByProductAndMonth();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/orderDetails", ctx -> {
            Validator<YearMonth> month = ctx.queryParamAsClass("month", YearMonth.class);
            var returns = api.orderDetails(ctx.queryParam("pnk"), month.get());
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });

        app.get("/app/stornoTable", ctx -> {
            var returns = api.getStornoByProductAndMonth();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/stornoDetails", ctx -> {
            Validator<YearMonth> month = ctx.queryParamAsClass("month", YearMonth.class);
            var returns = api.stornoDetails(ctx.queryParam("pnk"), month.get());
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/returnTable", ctx -> {
            var returns = api.getReturnsByProductAndMonth();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/stornoRateTable", ctx -> {
            var returns = api.getStornoRateByProductAndMonth();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/returnRateTable", ctx -> {
            var returns = api.getReturnRateByProductAndMonth();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/monthStats", ctx -> {
            var aggregateMonths = ctx.queryParamAsClass("aggregateMonths", Integer.class);
            var confidenceLevel = ctx.queryParamAsClass("confidenceLevel", Double.class);
            var startMonth = ctx.queryParamAsClass("startMonth", YearMonth.class);
            var endMonth = ctx.queryParamAsClass("endMonth", YearMonth.class);
            var returns = api.getMonthStats(startMonth.get(), endMonth.get(), aggregateMonths.get(), confidenceLevel.get());
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/monthStatsByCategory", ctx -> {
            var aggregateMonths = ctx.queryParamAsClass("aggregateMonths", Integer.class);
            var confidenceLevel = ctx.queryParamAsClass("confidenceLevel", Double.class);
            var startMonth = ctx.queryParamAsClass("startMonth", YearMonth.class);
            var endMonth = ctx.queryParamAsClass("endMonth", YearMonth.class);
            var returns = api.getMonthStatsByCategory(startMonth.get(), endMonth.get(), aggregateMonths.get(), confidenceLevel.get());
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/currentRatesTable", ctx -> {
            var returns = api.getCurrentMonthRatesTable();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/returnDetails", ctx -> {
            Validator<YearMonth> month = ctx.queryParamAsClass("month", YearMonth.class);
            var returns = api.returnDetails(ctx.queryParam("pnk"), month.get());
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/tasks", ctx -> {
            ctx.header("Cache-Control", "no-store");
            var returns = api.getTasks();
            if (returns == null) {
                ctx.status(500).result("{\"error\":\"Database error\"}");
            } else {
                ctx.json(returns);
            }
        });
        app.get("/app/tasks/history", ctx -> serveTaskHistory(ctx, api, false));
        app.get("/app/tasks/coverage", ctx -> serveTaskHistory(ctx, api, true));
        app.get("/app/tasks/active", ctx -> {
            ctx.header("Cache-Control", "no-store");
            ctx.json(new TaskSchedulerStatus(
                    backgroundJob.laneStatuses(), backgroundJob.stoppableTaskNames(), backgroundJob.stoppingTaskNames()
            ));
        });
        app.get("/app/tasks/paused", ctx -> {
            ctx.header("Cache-Control", "no-store");
            if (Boolean.parseBoolean(ctx.queryParam("includeExpiry"))) {
                var deadlines = new HashMap<String, String>();
                backgroundJob.pausedTaskDeadlines().forEach((name, until) -> deadlines.put(name, until.toString()));
                ctx.json(deadlines);
            } else {
                ctx.json(backgroundJob.pausedTaskNames());
            }
        });
    }

    static void serveProfitCalculatorOverrides(Context ctx, API api, boolean save) {
        ctx.header("Cache-Control", "no-store");
        final ProfitCalculatorOverrides.Request request;
        try {
            request = ProfitCalculatorOverrides.parse(mapper, ctx.body());
        } catch (IllegalArgumentException error) {
            ctx.status(400).json(Map.of("error", error.getMessage()));
            return;
        }
        try {
            if (save) {
                api.saveProfitCalculatorOverrides(request);
                // Readback is a separate request: a read failure cannot obscure a committed save.
                ctx.json(Map.of("saved", true));
            } else {
                ctx.json(api.previewProfitCalculatorCategory(request));
            }
        } catch (OverrideConflictException error) {
            ctx.status(409).json(Map.of("error", "Saved overrides changed. Revert to reload current values before saving again.",
                    "productCode", error.productCode()));
        } catch (IllegalArgumentException error) {
            ctx.status(400).json(Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            logger.log(SEVERE, "Failed to " + (save ? "save" : "preview") + " profit calculator overrides.", error);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveProfitCalculatorFbeTariffs(Context ctx, API api, boolean save) {
        ctx.header("Cache-Control", "no-store");
        try {
            if (save) {
                var request = ProfitCalculatorFbeTariffs.parse(mapper, ctx.body());
                api.saveProfitCalculatorFbeTariffs(request);
                // Reload separately: a read failure must not repeat a committed save.
                ctx.json(Map.of("saved", true));
            } else {
                ctx.json(api.getProfitCalculatorFbeTariffs());
            }
        } catch (ConflictException error) {
            ctx.status(409).json(Map.of("error", "Saved tariffs changed. Revert to reload current values before saving again.",
                    "id", error.tariffId()));
        } catch (IllegalArgumentException error) {
            ctx.status(400).json(Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            logger.log(SEVERE, "Failed to " + (save ? "save" : "load") + " FBE tariffs.", error);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveProfitCalculatorSettings(Context ctx, API api, boolean save) {
        ctx.header("Cache-Control", "no-store");
        try {
            if (save) {
                api.saveProfitCalculatorSettings(ProfitCalculatorSettings.parse(mapper, ctx.body()));
                ctx.json(Map.of("saved", true));
            } else {
                ctx.json(api.getProfitCalculatorSettings(ctx.queryParam("vendorGroup")));
            }
        } catch (ProfitCalculatorSettingsTable.ConflictException error) {
            ctx.status(409).json(Map.of("error", error.getMessage()));
        } catch (IllegalArgumentException error) {
            ctx.status(400).json(Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            logger.log(SEVERE, "Failed to " + (save ? "save" : "load") + " Date Calcul settings.", error);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveProfitCalculatorSharedSettings(Context ctx, API api, boolean save) {
        ctx.header("Cache-Control", "no-store");
        try {
            if (save) {
                api.saveProfitCalculatorSharedSettings(ProfitCalculatorSharedSettings.parse(mapper, ctx.body()));
                ctx.json(Map.of("saved", true));
            } else {
                ctx.json(api.getProfitCalculatorSharedSettings());
            }
        } catch (ProfitCalculatorSettingsTable.ConflictException error) {
            ctx.status(409).json(Map.of("error", error.getMessage()));
        } catch (IllegalArgumentException error) {
            ctx.status(400).json(Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            logger.log(SEVERE, "Failed to " + (save ? "save" : "load") + " shared Date Calcul settings.", error);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveProfitCalculatorSimulation(Context ctx, API api, boolean save) {
        ctx.header("Cache-Control", "no-store");
        try {
            if (save) {
                api.updateProfitCalculatorSimulation(ProfitCalculatorSimulation.parseChanges(mapper, ctx.body()));
                ctx.status(204);
            } else {
                ctx.contentType("application/json").result(api.getProfitCalculatorSimulation());
            }
        } catch (IllegalArgumentException error) {
            ctx.status(400).json(Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            logger.log(SEVERE, "Failed to " + (save ? "save" : "load") + " shared Simulation inputs.", error);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveProductVisits(Context ctx, API api) {
        ctx.header("Cache-Control", "no-store");
        try {
            var request = parseProductPerformanceRequest(ctx.queryParam("vendorId"), ctx.queryParam("productCode"), null);
            var response = api.getProductVisits(request.vendorId(), request.productCode());
            if (response.isEmpty()) {
                ctx.status(404).json(Map.of("error", "Product not found for the selected vendor"));
            } else {
                ctx.json(response.get());
            }
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load product visits.", e);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    record TaskHistoryRequest(String taskName, String status, LocalDate from, LocalDate to, int page, int pageSize) {
    }

    static TaskHistoryRequest parseTaskHistoryRequest(String taskName, String status, String from, String to,
                                                      String page, String pageSize, Clock clock) {
        var today = LocalDate.now(clock.withZone(ZoneId.of("Europe/Bucharest")));
        var end = to == null || to.isBlank() ? today : historyDate(to);
        var start = from == null || from.isBlank() ? end.minusDays(29) : historyDate(from);
        if (start.isAfter(end) || end.isAfter(today) || ChronoUnit.DAYS.between(start, end) >= 366) {
            throw new IllegalArgumentException("Choose up to 366 days, ending no later than today.");
        }
        var filterStatus = status == null || status.isBlank() ? null : status;
        if (filterStatus != null && !Set.of("RUNNING", "SUCCESS", "FAILED", "INTERRUPTED").contains(filterStatus)) {
            throw new IllegalArgumentException("Invalid history status.");
        }
        var filterName = taskName == null || taskName.isBlank() ? null : taskName;
        if (filterName != null && filterName.length() > 500) throw new IllegalArgumentException("Invalid task name.");
        return new TaskHistoryRequest(filterName, filterStatus, start, end,
                historyNumber(page, 1, 1_000_000, "page"), historyNumber(pageSize, 50, 200, "page size"));
    }

    private static LocalDate historyDate(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new IllegalArgumentException("Dates must use YYYY-MM-DD.");
        }
        try {
            var date = LocalDate.parse(value);
            if (date.getYear() < 1) throw new IllegalArgumentException("Invalid history date.");
            return date;
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid history date.");
        }
    }

    private static int historyNumber(String value, int fallback, int maximum, String label) {
        if (value == null || value.isBlank()) return fallback;
        try {
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            var result = Integer.parseInt(value);
            if (result < 1 || result > maximum) throw new NumberFormatException();
            return result;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid " + label + ".");
        }
    }

    static void serveTaskHistory(Context ctx, API api, boolean coverage) {
        ctx.header("Cache-Control", "no-store");
        try {
            var request = parseTaskHistoryRequest(ctx.queryParam("taskName"),
                    coverage ? null : ctx.queryParam("status"), ctx.queryParam("from"), ctx.queryParam("to"),
                    ctx.queryParam("page"), ctx.queryParam("pageSize"), Clock.systemUTC());
            if (coverage) {
                ctx.json(Map.of("days", api.getOfferCollectionDays(request.taskName(), request.from(), request.to())));
            } else {
                ctx.json(api.getTaskHistory(request.taskName(), request.status(), request.from(), request.to(),
                        request.page(), request.pageSize()));
            }
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load task history.", e);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveOverview(Context ctx, API api) {
        ctx.header("Cache-Control", "no-store");
        try {
            var monthParam = ctx.queryParam("month");
            var from = ctx.queryParam("from");
            var to = ctx.queryParam("to");
            if (from != null || to != null) {
                if (monthParam != null) throw new IllegalArgumentException("Choose either a month or a date range.");
                ctx.json(api.getOverviewRange(parseOverviewDate(from), parseOverviewDate(to)));
            } else {
                var month = parseOverviewMonth(monthParam);
                ctx.json(month == null ? api.getOverview() : api.getOverview(month));
            }
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load overview dashboard.", e);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static void serveGMVDashboard(Context ctx, API api) {
        ctx.header("Cache-Control", "no-store");
        try {
            var month = parseOverviewMonth(ctx.queryParam("month"));
            ctx.json(month == null ? api.getGMVDashboard() : api.getGMVDashboard(month));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
        } catch (UnsupportedCurrencyException e) {
            ctx.status(422).json(Map.of("error", e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to calculate GMV dashboard.", e);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    static YearMonth parseOverviewMonth(String value) {
        if (value == null) return null;
        if (!value.matches("[0-9]{4}-(0[1-9]|1[0-2])") || value.startsWith("0000-")) {
            throw new IllegalArgumentException("Month must use YYYY-MM format with a year from 0001 to 9999.");
        }
        return YearMonth.parse(value);
    }

    private static LocalDate parseOverviewDate(String value) {
        if (value != null && value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && !value.startsWith("0000-")) {
            try {
                return LocalDate.parse(value);
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("Enter valid dates in YYYY-MM-DD format.", e);
            }
        }
        throw new IllegalArgumentException("Enter both dates in YYYY-MM-DD format.");
    }

    static void computeGMVForPeriod(Context ctx, API api) {
        ctx.header("Cache-Control", "no-store");
        final GMVPeriodRequest request;
        try {
            request = parseGMVPeriodRequest(ctx.queryParam("productCode"),
                    ctx.queryParam("startDate"), ctx.queryParam("endDate"));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
            return;
        }
        try {
            var response = api.getGMVForPeriod(request.productCode(), request.startDate(), request.endDate());
            if (response.isEmpty()) {
                ctx.status(404).json(Map.of("error", "Product not found"));
            } else {
                ctx.json(response.orElseThrow());
            }
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to compute GMV for the requested period.", e);
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    private static void renderGMVPage(Context ctx, EmagMirrorDB mirrorDB) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        model.put("pageTitle", "GMV");
        model.putAll(defaultGMVPeriodDates(Clock.systemDefaultZone()));
        try {
            model.put("vendors", mirrorDB.getAllVendors());
            model.put("report", MonthlyGMVPage.from(mirrorDB.getGMVTable()));
            ctx.render("gmv.jte", model);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load GMV page.", e);
            ctx.status(500).result("Failed to load GMV.");
        }
    }

    static Map<String, String> defaultGMVPeriodDates(Clock clock) {
        var today = LocalDate.now(clock);
        return Map.of("defaultStartDate", today.minusDays(29).toString(), "defaultEndDate", today.toString());
    }

    private static void renderProductsPage(Context ctx, EmagMirrorDB mirrorDB) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        model.put("pageTitle", "Products");
        model.put("message", ctx.queryParam("message"));

        try {
            var vendors = mirrorDB.getAllVendors();
            var brands = mirrorDB.getAllBrands();
            model.put("vendors", vendors);
            model.put("brands", brands);
            model.put("fields", PRODUCT_TABLE_FIELDS);
            model.put("blankValues", blankProductFormValues());
            model.put("products", buildProductTableRows(mirrorDB.readProducts(), vendors, brands));
            ctx.render("products.jte", model);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load products page.", e);
            ctx.status(500).result("Failed to load products.");
        }
    }

    private static void renderEmployeesPage(Context ctx, EmagMirrorDB mirrorDB) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        model.put("pageTitle", "Employees");
        model.put("message", ctx.queryParam("message"));

        try {
            var employees = mirrorDB.readEmployeeData();
            var rows = buildEmployeeTableRows(employees);
            model.put("fields", EMPLOYEE_TABLE_FIELDS);
            model.put("blankValues", blankEmployeeFormValues(mirrorDB.nextEmployeeDataSourceRowNumber()));
            model.put("departments", employeeDepartments(rows));
            model.put("employees", rows);
            ctx.render("employees.jte", model);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load employees page.", e);
            ctx.status(500).result("Failed to load employees.");
        }
    }

    private static void renderCategoriesPage(Context ctx, EmagMirrorDB mirrorDB) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        model.put("pageTitle", "Categories");
        model.put("message", ctx.queryParam("message"));

        try {
            var categories = mirrorDB.readCategoryData();
            var rows = buildCategoryTableRows(categories);
            model.put("fields", CATEGORY_TABLE_FIELDS);
            model.put("blankValues", blankCategoryFormValues(mirrorDB.nextCategoryDataSourceRowNumber()));
            model.put("divisions", categoryDivisions(rows));
            model.put("categories", rows);
            ctx.render("categories.jte", model);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load categories page.", e);
            ctx.status(500).result("Failed to load categories.");
        }
    }

    private static void renderEditProductPage(Context ctx,
                                              EmagMirrorDB mirrorDB,
                                              String productCode,
                                              String error,
                                              Map<String, String> values) {
        if (productCode == null || productCode.isBlank()) {
            ctx.status(400).result("Missing product code.");
            return;
        }

        try {
            var formValues = values;
            if (formValues == null) {
                var product = mirrorDB.readProduct(productCode)
                        .orElse(null);
                if (product == null) {
                    ctx.status(404).result("Product not found.");
                    return;
                }
                formValues = productToFormValues(product);
            }
            renderProductFormPage(ctx, mirrorDB, "Update Product", "/private/products/update", "Update", true, error, formValues);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load product " + productCode + ".", e);
            ctx.status(500).result("Failed to load product.");
        }
    }

    private static void renderNewProductPage(Context ctx,
                                             EmagMirrorDB mirrorDB,
                                             String error,
                                             Map<String, String> values) {
        var formValues = values == null ? blankProductFormValues() : values;
        renderProductFormPage(ctx, mirrorDB, "New Product", "/private/products/insert", "Insert", false, error, formValues);
    }

    private static void updateProduct(Context ctx, EmagMirrorDB mirrorDB) {
        var values = readProductFormValues(ctx);
        try {
            var vendors = mirrorDB.getAllVendors();
            var brands = mirrorDB.getAllBrands();
            var product = productInfoFromValues(values, vendors, brands);
            var updatedRows = mirrorDB.updateProduct(product);
            if (updatedRows > 0) {
                redirectWithProductMessage(ctx, displayProductName(product) + " has been updated.");
            } else {
                renderProductFormPage(ctx, mirrorDB, "Update Product", "/private/products/update", "Update", true, "Product not found.", values);
            }
        } catch (IllegalArgumentException e) {
            renderProductFormPage(ctx, mirrorDB, "Update Product", "/private/products/update", "Update", true, e.getMessage(), values);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to update product.", e);
            renderProductFormPage(ctx, mirrorDB, "Update Product", "/private/products/update", "Update", true, "Database update failed: " + e.getMessage(), values);
        }
    }

    private static void insertProduct(Context ctx, EmagMirrorDB mirrorDB) {
        var values = readProductFormValues(ctx);
        try {
            var vendors = mirrorDB.getAllVendors();
            var brands = mirrorDB.getAllBrands();
            var product = productInfoFromValues(values, vendors, brands);
            var insertedRows = mirrorDB.insertProduct(product);
            if (insertedRows > 0) {
                redirectWithProductMessage(ctx, displayProductName(product) + " was inserted");
            } else {
                renderNewProductPage(ctx, mirrorDB, "Product could not be inserted. It may already exist.", values);
            }
        } catch (IllegalArgumentException e) {
            renderNewProductPage(ctx, mirrorDB, e.getMessage(), values);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to insert product.", e);
            renderNewProductPage(ctx, mirrorDB, "Database insert failed: " + e.getMessage(), values);
        }
    }

    private static void saveProductTableChanges(Context ctx, EmagMirrorDB mirrorDB) {
        final ProductSaveRequest request;
        try {
            request = mapper.readValue(ctx.body(), ProductSaveRequest.class);
        } catch (RuntimeException e) {
            ctx.status(400).json(new ProductSaveError("Invalid product changes payload."));
            return;
        }

        if (request.rows() == null || request.rows().isEmpty()) {
            ctx.json(new ProductSaveResponse("No product changes to save.", 0, 0));
            return;
        }

        try {
            var vendors = mirrorDB.getAllVendors();
            var brands = mirrorDB.getAllBrands();
            var writes = new ArrayList<EmagMirrorDB.ProductWrite>();
            for (var row : request.rows()) {
                if (row == null) {
                    continue;
                }
                var mode = row.mode() == null ? "" : row.mode();
                var values = normalizeProductFormValues(row.values());
                var product = productInfoFromValues(values, vendors, brands);

                switch (mode) {
                    case "update" -> {
                        var originalProductCode = blankToNull(row.productCode());
                        if (originalProductCode == null) {
                            throw new IllegalArgumentException("Missing original product_code for an edited row.");
                        }
                        if (!originalProductCode.equals(product.productCode())) {
                            throw new IllegalArgumentException("product_code cannot be changed for existing products.");
                        }
                        writes.add(new EmagMirrorDB.ProductWrite(product, false));
                    }
                    case "insert" -> writes.add(new EmagMirrorDB.ProductWrite(product, true));
                    default -> throw new IllegalArgumentException("Unknown product save mode: " + mode + ".");
                }
            }

            if (writes.isEmpty()) {
                ctx.json(new ProductSaveResponse("No product changes to save.", 0, 0));
                return;
            }

            var result = mirrorDB.saveProductChanges(writes);
            ctx.json(new ProductSaveResponse(productSaveMessage(result), result.inserted(), result.updated()));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(new ProductSaveError(e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to save product table changes.", e);
            ctx.status(500).json(new ProductSaveError("Database save failed: " + e.getMessage()));
        }
    }

    private static void saveEmployeeTableChanges(Context ctx, EmagMirrorDB mirrorDB) {
        final EmployeeSaveRequest request;
        try {
            request = mapper.readValue(ctx.body(), EmployeeSaveRequest.class);
        } catch (RuntimeException e) {
            ctx.status(400).json(new EmployeeSaveError("Invalid employee changes payload."));
            return;
        }

        if (request.rows() == null || request.rows().isEmpty()) {
            ctx.json(new EmployeeSaveResponse("No employee changes to save.", 0, 0));
            return;
        }

        try {
            var writes = new ArrayList<EmagMirrorDB.EmployeeWrite>();
            for (var row : request.rows()) {
                if (row == null) {
                    continue;
                }
                var mode = row.mode() == null ? "" : row.mode();
                var values = normalizeEmployeeFormValues(row.values());
                var employee = employeeInfoFromValues(values);

                switch (mode) {
                    case "update" -> {
                        var originalSourceRowNumber = parseRequiredPositiveInteger(row.sourceRowNumber(), "source_row_number");
                        if (originalSourceRowNumber != employee.sourceRowNumber()) {
                            throw new IllegalArgumentException("source_row_number cannot be changed for existing employee rows.");
                        }
                        writes.add(new EmagMirrorDB.EmployeeWrite(employee, false));
                    }
                    case "insert" -> writes.add(new EmagMirrorDB.EmployeeWrite(employee, true));
                    default -> throw new IllegalArgumentException("Unknown employee save mode: " + mode + ".");
                }
            }

            if (writes.isEmpty()) {
                ctx.json(new EmployeeSaveResponse("No employee changes to save.", 0, 0));
                return;
            }

            var result = mirrorDB.saveEmployeeDataChanges(writes);
            ctx.json(new EmployeeSaveResponse(employeeSaveMessage(result), result.inserted(), result.updated()));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(new EmployeeSaveError(e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to save employee table changes.", e);
            ctx.status(500).json(new EmployeeSaveError("Database save failed: " + e.getMessage()));
        }
    }

    private static void saveCategoryTableChanges(Context ctx, EmagMirrorDB mirrorDB) {
        final CategorySaveRequest request;
        try {
            request = mapper.readValue(ctx.body(), CategorySaveRequest.class);
        } catch (RuntimeException e) {
            ctx.status(400).json(new CategorySaveError("Invalid category changes payload."));
            return;
        }

        if (request.rows() == null || request.rows().isEmpty()) {
            ctx.json(new CategorySaveResponse("No category changes to save.", 0, 0));
            return;
        }

        try {
            var writes = new ArrayList<EmagMirrorDB.CategoryWrite>();
            for (var row : request.rows()) {
                if (row == null) {
                    continue;
                }
                var mode = row.mode() == null ? "" : row.mode();
                var values = normalizeCategoryFormValues(row.values());
                var category = categoryInfoFromValues(values);

                switch (mode) {
                    case "update" -> {
                        var originalSourceRowNumber = parseRequiredPositiveInteger(row.sourceRowNumber(), "source_row_number");
                        if (originalSourceRowNumber != category.sourceRowNumber()) {
                            throw new IllegalArgumentException("source_row_number cannot be changed for existing category rows.");
                        }
                        writes.add(new EmagMirrorDB.CategoryWrite(category, false));
                    }
                    case "insert" -> writes.add(new EmagMirrorDB.CategoryWrite(category, true));
                    default -> throw new IllegalArgumentException("Unknown category save mode: " + mode + ".");
                }
            }

            if (writes.isEmpty()) {
                ctx.json(new CategorySaveResponse("No category changes to save.", 0, 0));
                return;
            }

            var result = mirrorDB.saveCategoryDataChanges(writes);
            ctx.json(new CategorySaveResponse(categorySaveMessage(result), result.inserted(), result.updated()));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(new CategorySaveError(e.getMessage()));
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to save category table changes.", e);
            ctx.status(500).json(new CategorySaveError("Database save failed: " + e.getMessage()));
        }
    }

    private static void renderProductFormPage(Context ctx,
                                              EmagMirrorDB mirrorDB,
                                              String pageTitle,
                                              String action,
                                              String submitLabel,
                                              boolean readOnlyProductCode,
                                              String error,
                                              Map<String, String> values) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            return;
        }

        try {
            var brands = mirrorDB.getAllBrands();
            var normalizedValues = normalizeProductFormValues(values);
            normalizedValues.put("brand", brandInputValue(normalizedValues.get("brand"), normalizedValues.get("vendor"), brands));
            var model = new HashMap<String, Object>();
            model.put("userName", currentUser.username());
            model.put("userRole", currentUser.role().name());
            model.put("pageTitle", pageTitle);
            model.put("action", action);
            model.put("submitLabel", submitLabel);
            model.put("readOnlyProductCode", readOnlyProductCode);
            model.put("error", error);
            model.put("fields", PRODUCT_FORM_FIELDS);
            model.put("values", normalizedValues);
            model.put("vendors", mirrorDB.getAllVendors());
            model.put("brands", brands);
            ctx.render("product-form.jte", model);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to render product form.", e);
            ctx.status(500).result("Failed to render product form.");
        }
    }

    private static List<ProductTableRow> buildProductTableRows(List<ProductInfo> products, List<Vendor> vendors, List<Brand> brands) {
        var vendorNames = new HashMap<UUID, String>();
        for (var vendor : vendors) {
            if (vendor.id() != null) {
                vendorNames.put(vendor.id(), vendor.name());
            }
        }

        return sortProducts(products, "name").stream()
                .map(product -> new ProductTableRow(
                        product.productCode(),
                        product.vendor() == null ? "" : vendorNames.getOrDefault(product.vendor(), ""),
                        productToFormValues(product, brands)
                ))
                .toList();
    }

    private static List<EmployeeTableRow> buildEmployeeTableRows(List<EmployeeInfo> employees) {
        return employees.stream()
                .map(employee -> {
                    var values = employeeToFormValues(employee);
                    return new EmployeeTableRow(
                            employee.sourceRowNumber(),
                            values.getOrDefault("full_name", ""),
                            values.getOrDefault("company", ""),
                            values.getOrDefault("department", ""),
                            values
                    );
                })
                .toList();
    }

    private static List<CategoryTableRow> buildCategoryTableRows(List<CategoryInfo> categories) {
        return categories.stream()
                .map(category -> {
                    var values = categoryToFormValues(category);
                    return new CategoryTableRow(
                            category.sourceRowNumber(),
                            values.getOrDefault("subcategory_country", ""),
                            values.getOrDefault("big_category", ""),
                            values.getOrDefault("division", ""),
                            values
                    );
                })
                .toList();
    }

    private static List<String> employeeDepartments(List<EmployeeTableRow> rows) {
        return rows.stream()
                .map(EmployeeTableRow::department)
                .filter(department -> department != null && !department.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    private static List<String> categoryDivisions(List<CategoryTableRow> rows) {
        return rows.stream()
                .map(CategoryTableRow::division)
                .filter(division -> division != null && !division.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    private static List<ProductFormField> buildProductFormFields() {
        return Arrays.stream(ProductInfo.class.getRecordComponents())
                .map(component -> new ProductFormField(
                        component.getName(),
                        productFieldLabel(component.getName()),
                        productInputType(component),
                        "productCode".equals(component.getName()) || "name".equals(component.getName())
                ))
                .toList();
    }

    private static List<ProductFormField> buildProductTableFields(List<ProductFormField> formFields) {
        var stickyFields = List.of("name", "pnk", "productCode");
        var tableFields = new ArrayList<ProductFormField>();
        for (var stickyField : stickyFields) {
            for (var field : formFields) {
                if (stickyField.equals(field.name())) {
                    tableFields.add(field);
                    break;
                }
            }
        }
        for (var field : formFields) {
            if (!stickyFields.contains(field.name())) {
                tableFields.add(field);
            }
        }
        return List.copyOf(tableFields);
    }

    private static List<EmployeeFormField> buildEmployeeTableFields() {
        var fields = new ArrayList<EmployeeFormField>();
        fields.add(new EmployeeFormField("source_row_number", "source_row_number", "integer", true));
        var stickyFields = List.of("full_name", "company", "department");
        for (var stickyField : stickyFields) {
            for (var column : EmployeeColumn.values()) {
                if (stickyField.equals(column.dbColumn())) {
                    fields.add(employeeFormField(column));
                    break;
                }
            }
        }
        for (var column : EmployeeColumn.values()) {
            if (!stickyFields.contains(column.dbColumn())) {
                fields.add(employeeFormField(column));
            }
        }
        return List.copyOf(fields);
    }

    private static List<CategoryFormField> buildCategoryTableFields() {
        var fields = new ArrayList<CategoryFormField>();
        fields.add(new CategoryFormField("source_row_number", "source_row_number", "integer", true));
        var stickyFields = List.of("subcategory_country", "big_category", "division");
        for (var stickyField : stickyFields) {
            for (var column : CategoryColumn.values()) {
                if (stickyField.equals(column.dbColumn())) {
                    fields.add(categoryFormField(column));
                    break;
                }
            }
        }
        for (var column : CategoryColumn.values()) {
            if (!stickyFields.contains(column.dbColumn())) {
                fields.add(categoryFormField(column));
            }
        }
        return List.copyOf(fields);
    }

    private static EmployeeFormField employeeFormField(EmployeeColumn column) {
        return new EmployeeFormField(
                column.dbColumn(),
                column.dbColumn(),
                MULTILINE_EMPLOYEE_FIELDS.contains(column.dbColumn()) ? "textarea" : "text",
                column == EmployeeColumn.FULL_NAME
        );
    }

    private static CategoryFormField categoryFormField(CategoryColumn column) {
        return new CategoryFormField(
                column.dbColumn(),
                column.dbColumn(),
                column.integerColumn() ? "integer" : "text",
                column == CategoryColumn.SUBCATEGORY_COUNTRY
        );
    }

    private static String productInputType(RecordComponent component) {
        if ("vendor".equals(component.getName())) {
            return "vendor";
        }
        if ("brand".equals(component.getName())) {
            return "brand";
        }
        var type = component.getType();
        if (type == boolean.class) {
            return "boolean";
        }
        if (type == Boolean.class) {
            return "boolean";
        }
        if (type == BigDecimal.class) {
            return "decimal";
        }
        if (type == Integer.class || type == Long.class) {
            return "integer";
        }
        if (MULTILINE_PRODUCT_FIELDS.contains(component.getName())) {
            return "textarea";
        }
        return "text";
    }

    private static String productFieldLabel(String name) {
        return switch (name) {
            case "pnk" -> "emag_pnk";
            case "productCode" -> "product_code";
            default -> toSnakeCase(name);
        };
    }

    private static String toSnakeCase(String name) {
        var result = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (Character.isUpperCase(ch)) {
                result.append('_').append(Character.toLowerCase(ch));
            } else {
                result.append(ch);
            }
        }
        return result.toString();
    }

    private static Map<String, String> productToFormValues(ProductInfo product) {
        var values = new LinkedHashMap<String, String>();
        for (var component : ProductInfo.class.getRecordComponents()) {
            try {
                var value = component.getAccessor().invoke(product);
                values.put(component.getName(), value == null ? "" : value.toString());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Unable to read product field " + component.getName(), e);
            }
        }
        return values;
    }

    private static Map<String, String> productToFormValues(ProductInfo product, List<Brand> brands) {
        var values = productToFormValues(product);
        values.put("brand", brandInputValue(product.brand(), product.vendor(), brands));
        return values;
    }

    private static Map<String, String> employeeToFormValues(EmployeeInfo employee) {
        var values = new LinkedHashMap<String, String>();
        values.put("source_row_number", String.valueOf(employee.sourceRowNumber()));
        for (var column : EmployeeColumn.values()) {
            var value = employee.value(column);
            values.put(column.dbColumn(), value == null ? "" : value);
        }
        return values;
    }

    private static Map<String, String> categoryToFormValues(CategoryInfo category) {
        var values = new LinkedHashMap<String, String>();
        values.put("source_row_number", String.valueOf(category.sourceRowNumber()));
        for (var column : CategoryColumn.values()) {
            var value = category.value(column);
            values.put(column.dbColumn(), value == null ? "" : value);
        }
        return values;
    }

    private static String brandInputValue(String value, String vendorValue, List<Brand> brands) {
        return brandInputValue(value, parseUuidOrNull(vendorValue), brands);
    }

    private static String brandInputValue(String value, UUID vendor, List<Brand> brands) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return "";
        }
        var brandId = parseUuidOrNull(normalized);
        if (brandId != null && brands.stream().anyMatch(brand -> brandId.equals(brand.id()))) {
            return normalized;
        }
        return brands.stream()
                .filter(brand -> normalized.equals(brand.name()))
                .filter(brand -> vendor == null || vendor.equals(brand.vendor()))
                .map(brand -> brand.id() == null ? "" : brand.id().toString())
                .filter(id -> !id.isBlank())
                .findFirst()
                .orElse("");
    }

    private static UUID parseUuidOrNull(String value) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            return UUID.fromString(normalized);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> blankProductFormValues() {
        var values = new LinkedHashMap<String, String>();
        for (var field : PRODUCT_FORM_FIELDS) {
            values.put(field.name(), "boolean".equals(field.inputType()) ? "false" : "");
        }
        return values;
    }

    private static Map<String, String> blankEmployeeFormValues(int sourceRowNumber) {
        var values = new LinkedHashMap<String, String>();
        for (var field : EMPLOYEE_TABLE_FIELDS) {
            values.put(field.name(), "");
        }
        values.put("source_row_number", String.valueOf(sourceRowNumber));
        return values;
    }

    private static Map<String, String> blankCategoryFormValues(int sourceRowNumber) {
        var values = new LinkedHashMap<String, String>();
        for (var field : CATEGORY_TABLE_FIELDS) {
            values.put(field.name(), "");
        }
        values.put("source_row_number", String.valueOf(sourceRowNumber));
        return values;
    }

    private static Map<String, String> readProductFormValues(Context ctx) {
        var values = new LinkedHashMap<String, String>();
        for (var field : PRODUCT_FORM_FIELDS) {
            var value = ctx.formParam(field.name());
            if (value == null && "boolean".equals(field.inputType())) {
                value = "false";
            }
            values.put(field.name(), value == null ? "" : value);
        }
        return values;
    }

    private static Map<String, String> normalizeProductFormValues(Map<String, String> values) {
        var normalized = blankProductFormValues();
        if (values != null) {
            normalized.putAll(values);
        }
        return normalized;
    }

    private static Map<String, String> normalizeEmployeeFormValues(Map<String, String> values) {
        var normalized = new LinkedHashMap<String, String>();
        for (var field : EMPLOYEE_TABLE_FIELDS) {
            normalized.put(field.name(), "");
        }
        if (values != null) {
            normalized.putAll(values);
        }
        return normalized;
    }

    private static Map<String, String> normalizeCategoryFormValues(Map<String, String> values) {
        var normalized = new LinkedHashMap<String, String>();
        for (var field : CATEGORY_TABLE_FIELDS) {
            normalized.put(field.name(), "");
        }
        if (values != null) {
            normalized.putAll(values);
        }
        return normalized;
    }

    private static EmployeeInfo employeeInfoFromValues(Map<String, String> values) {
        var sourceRowNumber = parseRequiredPositiveInteger(values.get("source_row_number"), "source_row_number");
        var sourceValues = new ArrayList<String>();
        for (int i = 0; i < ro.sellfluence.db.EmployeeDataTable.SOURCE_COLUMN_COUNT; i++) {
            sourceValues.add(null);
        }
        for (var column : EmployeeColumn.values()) {
            var value = blankToNull(values.get(column.dbColumn()));
            if (column == EmployeeColumn.FULL_NAME && value == null) {
                throw new IllegalArgumentException("full_name is required.");
            }
            sourceValues.set(column.sheetIndex() - 1, value);
        }
        return new EmployeeInfo(sourceRowNumber, sourceValues);
    }

    private static CategoryInfo categoryInfoFromValues(Map<String, String> values) {
        var sourceRowNumber = parseRequiredPositiveInteger(values.get("source_row_number"), "source_row_number");
        var sourceValues = new ArrayList<String>();
        for (int i = 0; i < ro.sellfluence.db.CategoryDataTable.SOURCE_COLUMN_COUNT; i++) {
            sourceValues.add(null);
        }
        for (var column : CategoryColumn.values()) {
            var value = blankToNull(values.get(column.dbColumn()));
            if (column == CategoryColumn.SUBCATEGORY_COUNTRY && value == null) {
                throw new IllegalArgumentException("subcategory_country is required.");
            }
            if (column.integerColumn()) {
                var parsed = parseInteger(value, column.dbColumn());
                value = parsed == null ? null : parsed.toString();
            }
            sourceValues.set(column.sheetIndex() - 1, value);
        }
        return new CategoryInfo(sourceRowNumber, sourceValues);
    }

    private static ProductInfo productInfoFromValues(Map<String, String> values, List<Vendor> vendors, List<Brand> brands) {
        var components = ProductInfo.class.getRecordComponents();
        var parameterTypes = Arrays.stream(components)
                .map(RecordComponent::getType)
                .toArray(Class<?>[]::new);
        var arguments = new Object[components.length];
        var selectedVendor = parseVendor(values.get("vendor"), vendors);
        for (int i = 0; i < components.length; i++) {
            arguments[i] = parseProductValue(components[i], values.get(components[i].getName()), vendors, brands, selectedVendor);
        }
        try {
            return ProductInfo.class.getDeclaredConstructor(parameterTypes).newInstance(arguments);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to create product from form values.", e);
        }
    }

    private static Object parseProductValue(RecordComponent component, String value, List<Vendor> vendors, List<Brand> brands, UUID selectedVendor) {
        var name = component.getName();
        if ("vendor".equals(name)) {
            return selectedVendor;
        }
        if ("brand".equals(name)) {
            return parseBrand(value, brands, selectedVendor);
        }

        var label = productFieldLabel(name);
        var type = component.getType();
        if (type == String.class) {
            var stringValue = blankToNull(value);
            if ("productCode".equals(name) && stringValue == null) {
                throw new IllegalArgumentException("product_code is required.");
            }
            if ("name".equals(name)) {
                if (stringValue == null) {
                    throw new IllegalArgumentException("name is required.");
                }
                if (!ProductInfo.hasValidName(stringValue)) {
                    throw new IllegalArgumentException("name must match " + ProductInfo.NAME_PATTERN_REGEX + ".");
                }
            }
            return stringValue;
        }
        if (type == boolean.class) {
            return parseBoolean(value, label, false);
        }
        if (type == Boolean.class) {
            return parseBoolean(value, label, true);
        }
        if (type == BigDecimal.class) {
            return parseBigDecimal(value, label);
        }
        if (type == Integer.class) {
            return parseInteger(value, label);
        }
        if (type == Long.class) {
            return parseLong(value, label);
        }
        throw new IllegalArgumentException("Unsupported product field type for " + label + ".");
    }

    private static String parseBrand(String value, List<Brand> brands, UUID selectedVendor) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return null;
        }
        final UUID brandId;
        try {
            brandId = UUID.fromString(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Select an existing brand.");
        }
        var selectedBrand = brands.stream()
                .filter(brand -> brandId.equals(brand.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Select an existing brand."));
        if (selectedVendor == null) {
            throw new IllegalArgumentException("A product brand requires a vendor.");
        }
        if (!selectedVendor.equals(selectedBrand.vendor())) {
            throw new IllegalArgumentException("Select a brand for the selected vendor.");
        }
        return selectedBrand.name();
    }

    private static UUID parseVendor(String value, List<Vendor> vendors) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return null;
        }
        final UUID vendorId;
        try {
            vendorId = UUID.fromString(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Select an existing vendor.");
        }
        var exists = vendors.stream().anyMatch(vendor -> vendorId.equals(vendor.id()));
        if (!exists) {
            throw new IllegalArgumentException("Select an existing vendor.");
        }
        return vendorId;
    }

    private static Boolean parseBoolean(String value, String label, boolean nullable) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return nullable ? null : false;
        }
        return switch (normalized.toLowerCase()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(label + " must be true or false.");
        };
    }

    private static BigDecimal parseBigDecimal(String value, String label) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            return new BigDecimal(normalized);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a decimal number.");
        }
    }

    private static Integer parseInteger(String value, String label) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            return Integer.parseInt(normalized);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be an integer.");
        }
    }

    private static int parseRequiredPositiveInteger(String value, String label) {
        var parsed = parseInteger(value, label);
        if (parsed == null || parsed <= 0) {
            throw new IllegalArgumentException(label + " is required and must be a positive integer.");
        }
        return parsed;
    }

    private static Long parseLong(String value, String label) {
        var normalized = blankToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            return Long.parseLong(normalized);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be an integer.");
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        var normalized = value.trim();
        return normalized.isBlank() ? null : normalized;
    }

    private static String displayProductName(ProductInfo product) {
        var name = blankToNull(product.name());
        return name == null ? product.productCode() : name;
    }

    private static String productSaveMessage(EmagMirrorDB.ProductWriteResult result) {
        var parts = new ArrayList<String>();
        if (result.updated() > 0) {
            parts.add(result.updated() + " updated");
        }
        if (result.inserted() > 0) {
            parts.add(result.inserted() + " inserted");
        }
        return parts.isEmpty() ? "No product changes to save." : "Saved product changes: " + String.join(", ", parts) + ".";
    }

    private static String employeeSaveMessage(EmagMirrorDB.EmployeeWriteResult result) {
        var parts = new ArrayList<String>();
        if (result.updated() > 0) {
            parts.add(result.updated() + " updated");
        }
        if (result.inserted() > 0) {
            parts.add(result.inserted() + " inserted");
        }
        return parts.isEmpty() ? "No employee changes to save." : "Saved employee changes: " + String.join(", ", parts) + ".";
    }

    private static String categorySaveMessage(EmagMirrorDB.CategoryWriteResult result) {
        var parts = new ArrayList<String>();
        if (result.updated() > 0) {
            parts.add(result.updated() + " updated");
        }
        if (result.inserted() > 0) {
            parts.add(result.inserted() + " inserted");
        }
        return parts.isEmpty() ? "No category changes to save." : "Saved category changes: " + String.join(", ", parts) + ".";
    }

    private static void redirectWithProductMessage(Context ctx, String message) {
        ctx.redirect("/private/products?message=" + URLEncoder.encode(message, StandardCharsets.UTF_8));
    }

    private static void insertBrand(Context ctx, EmagMirrorDB mirrorDB) {
        try {
            var name = requiredBrandName(ctx.formParam("name"));
            var vendor = parseVendor(ctx.formParam("vendor"), mirrorDB.getAllVendors());
            if (vendor == null) {
                throw new IllegalArgumentException("Select a vendor.");
            }
            var insertedRows = mirrorDB.insertBrand(name, vendor);
            if (insertedRows > 0) {
                redirectWithBrandMessage(ctx, "message", name + " was inserted.");
            } else {
                redirectWithBrandMessage(ctx, "error", name + " already exists for this vendor.");
            }
        } catch (IllegalArgumentException e) {
            redirectWithBrandMessage(ctx, "error", e.getMessage());
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to insert brand.", e);
            redirectWithBrandMessage(ctx, "error", "Database insert failed: " + e.getMessage());
        }
    }

    private static void deleteBrand(Context ctx, EmagMirrorDB mirrorDB) {
        final UUID brandId;
        try {
            brandId = UUID.fromString(ctx.pathParam("brandId"));
        } catch (IllegalArgumentException e) {
            redirectWithBrandMessage(ctx, "error", "Invalid brand id.");
            return;
        }

        try {
            var deletedRows = mirrorDB.deleteBrand(brandId);
            if (deletedRows > 0) {
                redirectWithBrandMessage(ctx, "message", "Brand deleted.");
            } else {
                redirectWithBrandMessage(ctx, "error", "Brand not found.");
            }
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to delete brand " + brandId + ".", e);
            redirectWithBrandMessage(ctx, "error", "Database delete failed: " + e.getMessage());
        }
    }

    private static String requiredBrandName(String name) {
        var normalized = blankToNull(name);
        if (normalized == null) {
            throw new IllegalArgumentException("Brand name is required.");
        }
        return normalized;
    }

    private static void redirectWithBrandMessage(Context ctx, String parameter, String message) {
        ctx.redirect("/admin/db-explorer/brands?" + parameter + "=" + URLEncoder.encode(message, StandardCharsets.UTF_8));
    }

    private static void renderMikiReports(Context ctx, EmagMirrorDB mirrorDB) {
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null || currentUser.role() == nobody) return;
        ctx.header("Cache-Control", "no-store");

        String query = Objects.toString(ctx.queryParam("q"), "").strip();
        String productQuery = Objects.toString(ctx.queryParam("product"), "").strip();
        List<MikiReports.WorkbookOption> workbooks = List.of();
        MikiReports.Report report = null;
        String errorMessage = null;
        try {
            if (query.length() > 150 || productQuery.length() > 150) {
                throw new IllegalArgumentException("Căutarea poate avea cel mult 150 de caractere.");
            }
            workbooks = mirrorDB.mikiReportCatalog("");
            String file = ctx.queryParam("file");
            if (file != null && !file.isBlank()) {
                if (!file.matches("[A-Za-z0-9_-]{1,200}")) {
                    throw new IllegalArgumentException("Identificator de raport invalid.");
                }
                Integer sheet = mikiNumber(ctx.queryParam("sheet"), "Foaie invalidă.");
                String yearSelection = ctx.queryParam("year");
                Integer year = "all".equals(yearSelection) ? null : mikiNumber(yearSelection, "An invalid.");
                Integer page = mikiNumber(ctx.queryParam("page"), "Pagină invalidă.");
                report = mirrorDB.mikiReport(file, sheet, year, productQuery, page == null ? 1 : page);
                if (workbooks.stream().noneMatch(option -> option.fileId().equals(file))) {
                    var withSelected = new ArrayList<>(workbooks);
                    withSelected.addFirst(report.workbook());
                    workbooks = withSelected;
                }
            }
        } catch (MikiReports.NotFound missing) {
            ctx.status(404);
            errorMessage = "Raportul sau foaia nu a fost găsită.";
        } catch (IllegalArgumentException invalid) {
            ctx.status(400);
            errorMessage = invalid.getMessage();
        } catch (SQLException failure) {
            logger.log(SEVERE, "Failed to load Miki market reports", failure);
            ctx.status(500);
            errorMessage = "Rapoartele nu au putut fi încărcate. Încearcă din nou.";
        }

        var sheetLinks = new HashMap<Integer, String>();
        String previousPageUrl = null;
        String nextPageUrl = null;
        if (report != null) {
            String file = report.workbook().fileId();
            int sheet = report.selectedSheet().sourceSheetId();
            for (var option : report.sheets()) {
                sheetLinks.put(option.sourceSheetId(),
                        mikiReportUrl(file, option.sourceSheetId(), null, query, productQuery, 1));
            }
            if (report.page() > 1) {
                previousPageUrl = mikiReportUrl(file, sheet, report.selectedYear(), query, productQuery, report.page() - 1);
            }
            if (report.page() < report.totalPages()) {
                nextPageUrl = mikiReportUrl(file, sheet, report.selectedYear(), query, productQuery, report.page() + 1);
            }
        }

        var model = new HashMap<String, Object>();
        model.put("userName", currentUser.username());
        model.put("userRole", currentUser.role().name());
        model.put("pageTitle", "Rapoarte Miki");
        model.put("workbooks", workbooks);
        model.put("query", query);
        model.put("productQuery", productQuery);
        model.put("report", report);
        model.put("errorMessage", errorMessage);
        model.put("sheetLinks", sheetLinks);
        model.put("previousPageUrl", previousPageUrl);
        model.put("nextPageUrl", nextPageUrl);
        ctx.render("rapoarte-miki.jte", model);
    }

    private static Integer mikiNumber(String value, String message) {
        if (value == null || value.isBlank()) return null;
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String mikiReportUrl(String file, int sheet, Integer year, String query, String productQuery, int page) {
        var url = new StringBuilder("/private/rapoarte-miki?file=")
                .append(URLEncoder.encode(file, StandardCharsets.UTF_8)).append("&sheet=").append(sheet);
        if (year != null) url.append("&year=").append(year);
        if (!query.isEmpty()) url.append("&q=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
        if (!productQuery.isEmpty()) url.append("&product=").append(URLEncoder.encode(productQuery, StandardCharsets.UTF_8));
        if (page > 1) url.append("&page=").append(page);
        return url.toString();
    }

    private static void renderPage(Context ctx, EmagMirrorDB mirrorDB, String page) {
        if (!page.matches("[a-zA-Z0-9_-]+")) {
            ctx.status(400).result("Invalid page name");
            return;
        }
        if ("db-explorer".equals(page) && ctx.path().startsWith("/admin/")) {
            ctx.redirect("/admin/db-explorer/products");
            return;
        }
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            return;
        }
        String username = currentUser.username();
        PassKey.Role role = currentUser.role();

        boolean adminOnlyPage = "users".equals(page) || "db-explorer".equals(page)
                || "logs".equals(page) || "thread-dump".equals(page) || "usage".equals(page);
        boolean isAdminArea = ctx.path().startsWith("/admin/");
        if (adminOnlyPage && (role != admin || !isAdminArea)) {
            ctx.status(FORBIDDEN);
            return;
        }
        var model = new HashMap<String, Object>();
        model.put("userName", username);
        model.put("userRole", role.name());
        model.put("pageTitle", toPageTitle(page));
        if ("users".equals(page)) {
            try {
                model.put("users", mirrorDB.listUsers());
            } catch (SQLException e) {
                logger.log(SEVERE, "Failed to load users page.", e);
                ctx.status(500).result("Failed to load users.");
                return;
            }
            model.put("message", ctx.queryParam("message"));
            model.put("error", ctx.queryParam("error"));
        }
        ctx.render(page + ".jte", model);
    }

    private static void renderDBExplorerSubPage(Context ctx, EmagMirrorDB mirrorDB, String subPage) {
        if (!subPage.matches("[a-zA-Z0-9_-]+")) {
            ctx.status(400).result("Invalid sub-page name");
            return;
        }
        var currentUser = resolveCurrentUser(ctx);
        if (currentUser == null) {
            ctx.redirect("/");
            return;
        }
        String username = currentUser.username();
        PassKey.Role role = currentUser.role();
        if (role != admin) {
            ctx.status(FORBIDDEN);
            return;
        }

        var model = new HashMap<String, Object>();
        model.put("userName", username);
        model.put("userRole", role.name());
        model.put("pageTitle", "DB Explorer");

        try {
            switch (subPage) {
                case "products" -> {
                    String sort = normalizeProductSort(ctx.queryParam("sort"));
                    model.put("activeSubPage", "products");
                    model.put("activeSort", sort);
                    model.put("currentMonth", YearMonth.now().toString());
                    model.put("products", sortProducts(mirrorDB.readProducts(), sort));
                    ctx.render("db-explorer-products.jte", model);
                }
                case "vendors" -> {
                    model.put("activeSubPage", "vendors");
                    model.put("vendors", mirrorDB.getAllVendors());
                    ctx.render("db-explorer-vendors.jte", model);
                }
                case "brands" -> {
                    model.put("activeSubPage", "brands");
                    model.put("brands", mirrorDB.getAllBrands());
                    model.put("vendors", mirrorDB.getAllVendors());
                    model.put("message", ctx.queryParam("message"));
                    model.put("error", ctx.queryParam("error"));
                    ctx.render("db-explorer-brands.jte", model);
                }
                case "order-counts-by-products" -> renderOrderCountsByProductsPage(ctx, mirrorDB, model);
                default -> ctx.status(404).result("Unknown DB Explorer page.");
            }
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load DB Explorer page " + subPage + ".", e);
            ctx.status(500).result("Failed to load DB Explorer page.");
        }
    }

    private static void renderOrderCountsByProductsPage(Context ctx,
                                                        EmagMirrorDB mirrorDB,
                                                        HashMap<String, Object> model) throws SQLException {
        var products = sortProducts(mirrorDB.readProducts(), "name");
        var selectedProduct = resolveSelectedProduct(products, ctx.queryParam("productCode"));

        var availableMonths = mirrorDB.getSalesDailyDateRange()
                .map(Server::buildSalesDailyMonths)
                .orElse(List.of());

        var currentMonth = YearMonth.now();
        var selectedMonth = resolveSelectedMonth(
                availableMonths,
                parseYearMonth(ctx.queryParam("month")),
                currentMonth
        );

        var soldQtyByDay = new HashMap<LocalDate, Long>();
        if (selectedProduct != null && selectedProduct.productCode() != null && !selectedProduct.productCode().isBlank()) {
            soldQtyByDay.putAll(mirrorDB.countSalesByDayForProductAndMonth(selectedProduct.productCode(), selectedMonth));
        }

        model.put("pageTitle", "Order counts by products");
        model.put("activeSubPage", "order-counts-by-products");
        model.put("products", products);
        model.put("months", availableMonths);
        model.put("selectedProductCode", selectedProduct == null ? "" : selectedProduct.productCode());
        model.put("selectedMonth", selectedMonth.toString());
        model.put("monthDays", buildMonthDays(selectedMonth));
        model.put("soldQtyByDay", soldQtyByDay);
        ctx.render("db-explorer-order-counts-by-products.jte", model);
    }

    private static ProductInfo resolveSelectedProduct(List<ProductInfo> products, String productCode) {
        var defaultProduct = products.stream()
                .filter(product -> product.productCode() != null && !product.productCode().isBlank())
                .findFirst()
                .orElse(null);
        if (productCode == null || productCode.isBlank()) {
            return defaultProduct;
        }
        return products.stream()
                .filter(product -> productCode.equals(product.productCode()))
                .findFirst()
                .orElse(defaultProduct);
    }

    private static YearMonth resolveSelectedMonth(List<YearMonth> availableMonths,
                                                  YearMonth requestedMonth,
                                                  YearMonth currentMonth) {
        var selectedMonth = requestedMonth == null ? currentMonth : requestedMonth;
        if (availableMonths.isEmpty()) {
            return selectedMonth;
        }
        if (availableMonths.contains(selectedMonth)) {
            return selectedMonth;
        }
        if (availableMonths.contains(currentMonth)) {
            return currentMonth;
        }
        return availableMonths.get(availableMonths.size() - 1);
    }

    private static YearMonth parseYearMonth(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return YearMonth.parse(text);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    private static LocalDate parseLocalDate(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    private static UUID parseAdsVendorId(Context ctx) {
        try {
            return parseAdsVendorId(ctx.queryParam("vendorId"));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
            return null;
        }
    }

    static UUID parseAdsVendorId(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new IllegalArgumentException("Invalid or missing vendorId");
        }
        return UUID.fromString(value);
    }

    record GMVPeriodRequest(String productCode, LocalDate startDate, LocalDate endDate) {
    }

    static GMVPeriodRequest parseGMVPeriodRequest(String productCode, String startDate, String endDate) {
        if (productCode == null || productCode.isBlank()) {
            throw new IllegalArgumentException("Select a product.");
        }
        var start = parseLocalDate(startDate);
        var end = parseLocalDate(endDate);
        if (start == null) {
            throw new IllegalArgumentException("Choose a valid start date.");
        }
        if (end == null) {
            throw new IllegalArgumentException("Choose a valid end date.");
        }
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("End date must be on or after start date.");
        }
        return new GMVPeriodRequest(productCode, start, end);
    }

    record ProfitCalculatorCategoryRequest(String vendorGroup, String category) {
    }

    static ProfitCalculatorCategoryRequest parseProfitCalculatorCategoryRequest(String vendorGroup, String category) {
        if (vendorGroup == null || vendorGroup.isBlank()) {
            throw new IllegalArgumentException("Invalid or missing vendorGroup");
        }
        if (category == null || category.isBlank()) {
            throw new IllegalArgumentException("Invalid or missing category");
        }
        return new ProfitCalculatorCategoryRequest(vendorGroup.strip(), category.strip());
    }

    record ProductPerformanceRequest(UUID vendorId, String productCode, Period period) {
    }

    static ProductPerformanceRequest parseProductPerformanceRequest(String vendorId, String productCode, String period) {
        var parsedVendorId = parseAdsVendorId(vendorId);
        if (productCode == null || productCode.isBlank()) {
            throw new IllegalArgumentException("Invalid or missing productCode");
        }
        return new ProductPerformanceRequest(parsedVendorId, productCode, Period.parse(period));
    }

    private static AdsReportPeriod parseAdsReportPeriod(Context ctx) {
        try {
            return parseAdsReportPeriod(
                    ctx.queryParam("date"),
                    ctx.queryParam("dateFrom"),
                    ctx.queryParam("dateTo")
            );
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", e.getMessage()));
            return null;
        }
    }

    static AdsReportPeriod parseAdsReportPeriod(String date, String dateFrom, String dateTo) {
        boolean hasDate = date != null;
        boolean hasDateFrom = dateFrom != null;
        boolean hasDateTo = dateTo != null;

        if (hasDate) {
            if (hasDateFrom || hasDateTo) {
                throw new IllegalArgumentException("date cannot be combined with dateFrom or dateTo");
            }
            return AdsReportPeriod.singleDay(requireAdsReportDate("date", date));
        }

        if (!hasDateFrom || !hasDateTo) {
            throw new IllegalArgumentException("Provide either date or both dateFrom and dateTo");
        }

        return new AdsReportPeriod(
                requireAdsReportDate("dateFrom", dateFrom),
                requireAdsReportDate("dateTo", dateTo)
        );
    }

    private static LocalDate requireAdsReportDate(String parameterName, String value) {
        var date = parseLocalDate(value);
        if (date == null) {
            throw new IllegalArgumentException("Invalid or missing " + parameterName);
        }
        return date;
    }

    private static Integer parseIntOrNull(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static List<YearMonth> buildSalesDailyMonths(EmagMirrorDB.SalesDailyDateRange range) {
        var start = YearMonth.from(range.startDate());
        var end = YearMonth.from(range.endDate());
        var months = new ArrayList<YearMonth>();
        for (var month = start; !month.isAfter(end); month = month.plusMonths(1)) {
            months.add(month);
        }
        return months;
    }

    private static List<LocalDate> buildMonthDays(YearMonth month) {
        var days = new ArrayList<LocalDate>(month.lengthOfMonth());
        for (int day = 1; day <= month.lengthOfMonth(); day++) {
            days.add(month.atDay(day));
        }
        return days;
    }

    private static String normalizeProductSort(String sort) {
        if (sort == null) {
            return "name";
        }
        return switch (sort) {
            case "name", "product_code", "emag_pnk" -> sort;
            default -> "name";
        };
    }

    private static List<ProductInfo> sortProducts(List<ProductInfo> products, String sort) {
        var nameComparator = Comparator.nullsLast(ProductInfo.nameComparatorString);
        Comparator<ProductInfo> comparator = switch (sort) {
            case "product_code" ->
                    Comparator.comparing(ProductInfo::productCode, Comparator.nullsFirst(String::compareTo))
                            .thenComparing(ProductInfo::name, nameComparator);
            case "emag_pnk" -> Comparator.comparing(ProductInfo::pnk, Comparator.nullsFirst(String::compareTo))
                    .thenComparing(ProductInfo::name, nameComparator);
            case "name" -> Comparator.comparing(ProductInfo::name, nameComparator)
                    .thenComparing(ProductInfo::productCode, Comparator.nullsFirst(String::compareTo));
            default -> throw new IllegalArgumentException("Unknown sort option: " + sort);
        };
        return products.stream().sorted(comparator).toList();
    }

    private static void changeUserRole(Context ctx, EmagMirrorDB mirrorDB) {
        final long userId;
        try {
            userId = Long.parseLong(ctx.pathParam("userId"));
        } catch (NumberFormatException e) {
            ctx.status(400).result("Invalid user id.");
            return;
        }

        String roleParam = ctx.formParam("role");
        PassKey.Role newRole = switch (roleParam) {
            case "user" -> user;
            case "admin" -> admin;
            case "nobody" -> nobody;
            case null, default -> null;
        };
        if (newRole == null) {
            ctx.status(400).result("Invalid role.");
            return;
        }

        try {
            if (!withoutAuthenticationAndTotalyUnsafe) {
                Object sessionUser = ctx.sessionAttribute("user");
                if (!(sessionUser instanceof User(String currentUsername, PassKey.Role _))) {
                    ctx.status(FORBIDDEN);
                    return;
                }
                var currentUserId = mirrorDB.findUserIdByUsername(currentUsername);
                if (currentUserId.isPresent() && currentUserId.get() == userId) {
                    ctx.redirect("/admin/users?error=You+cannot+change+your+own+role");
                    return;
                }
            }

            int updated = mirrorDB.updateUserRole(userId, newRole);
            if (updated > 0) {
                ctx.redirect("/admin/users?message=Role+updated");
            } else {
                ctx.redirect("/admin/users?error=User+not+found");
            }
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to update role for user id " + userId, e);
            ctx.redirect("/admin/users?error=Failed+to+update+role");
        }
    }

    private static void deleteUser(Context ctx, EmagMirrorDB mirrorDB) {
        final long userId;
        try {
            userId = Long.parseLong(ctx.pathParam("userId"));
        } catch (NumberFormatException e) {
            ctx.status(400).result("Invalid user id.");
            return;
        }

        try {
            if (!withoutAuthenticationAndTotalyUnsafe) {
                Object sessionUser = ctx.sessionAttribute("user");
                if (!(sessionUser instanceof User(String currentUsername, PassKey.Role _))) {
                    ctx.status(FORBIDDEN);
                    return;
                }
                var currentUserId = mirrorDB.findUserIdByUsername(currentUsername);
                if (currentUserId.isPresent() && currentUserId.get() == userId) {
                    ctx.redirect("/admin/users?error=You+cannot+delete+your+own+account");
                    return;
                }
            }

            int deleted = mirrorDB.deleteUser(userId);
            if (deleted > 0) {
                ctx.redirect("/admin/users?message=User+deleted");
            } else {
                ctx.redirect("/admin/users?error=User+not+found");
            }
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to delete user id " + userId, e);
            ctx.redirect("/admin/users?error=Failed+to+delete+user");
        }
    }

    static String toPageTitle(String page) {
        if ("stocuri-categorii".equals(page)) return "Categorii de stocuri";
        if ("stocuri-centralizator".equals(page)) return "Centralizator stoc";
        if ("overview".equals(page)) return "Sales Dashboard";
        if ("gmv-dashboard".equals(page)) return "GMV Dashboard";
        if ("profit-exposure".equals(page)) return "Calc. Expunere & Profit";
        if ("profit-by-category".equals(page)) return "By Category";
        if ("profit-simulation".equals(page)) return "Simulation";
        if ("profit-fbe-tariffs".equals(page)) return "FBE Tariffs";
        if ("profit-date-calcul".equals(page)) return "Date Calcul";
        if ("db-explorer".equals(page)) {
            return "DB Explorer";
        }
        var words = page.split("-");
        return Arrays.stream(words)
                .map(String::trim)
                .map(word -> word.substring(0, 1).toUpperCase() + word.substring(1))
                .collect(Collectors.joining(" "));
    }

    private static User resolveCurrentUser(Context ctx) {
        Object userAttribute = ctx.sessionAttribute("user");
        if (userAttribute instanceof User appUser) {
            return appUser;
        }
        if (withoutAuthenticationAndTotalyUnsafe) {
            return unsafeUser;
        }
        return null;
    }

    private static User requireAdmin(Context ctx) {
        User currentUser = resolveCurrentUser(ctx);
        if (currentUser == null || currentUser.role() != admin) {
            ctx.status(FORBIDDEN);
            return null;
        }
        return currentUser;
    }

    private static void checkRole(Context ctx, PassKey.Role minimalRole) {
        if (withoutAuthenticationAndTotalyUnsafe) {
            return;
        }
        var session = ctx.req().getSession(false);
        if (minimalRole != null) {  // No checks if no role is required.
            if (session == null) {
                ctx.redirect("/");
                return;
            }
            if (!(session.getAttribute("user") instanceof User(String username, PassKey.Role role))) {
                ctx.status(FORBIDDEN).skipRemainingHandlers();
                return;
            }
            if (role == nobody) {
                ctx.redirect("/welcome.html");
            } else if (role.ordinal() < minimalRole.ordinal()) {
                ctx.status(FORBIDDEN).skipRemainingHandlers();
            } else {
                logger.log(INFO, "User = " + username);
            }
        }
    }

    static gg.jte.TemplateEngine createJteEngine() {
        return gg.jte.TemplateEngine.create(
                new gg.jte.resolve.DirectoryCodeResolver(Paths.get("src/main/jte")),
                Paths.get("target", "jte-classes"),
                gg.jte.ContentType.Html,
                Server.class.getClassLoader()
        );
    }

    private static void performBackgroundWork(BackgroundJob job) {
        try {
            job.performWork();
        } catch (Exception e) {
            logger.log(SEVERE, "BackgroundJob failed.", e);
        }
    }

    private static void awaitTermination(ExecutorService executor, String description) {
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                logger.log(WARNING, "Forcing shutdown of {0}.", description);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}

/*
   -- Auto-clean job is a good idea:
   -- delete from webauthn_challenge where (is_used or now() > expires_at);
 */

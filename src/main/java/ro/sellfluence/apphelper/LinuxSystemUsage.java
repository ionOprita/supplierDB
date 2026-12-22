package ro.sellfluence.apphelper;

import org.jspecify.annotations.Nullable;
import ro.sellfluence.db.SystemUsage;
import ro.sellfluence.support.Logs;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

final class LinuxSystemUsage {
    private static final Path PROC = Path.of("/proc");
    private static final Path SUPPLIERDB_HOME = Path.of("/var/lib/supplierdb");
    private static final Path POSTGRES_SOCKET = Path.of("/run/supplierdb-postgresql-usage.sock");
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POSTGRES_TIMEOUT = Duration.ofSeconds(60);
    private static final long CHECKPOINT_MILLIS = 200;
    private static final Pattern POSTGRES_REPORT = Pattern.compile("(-|[0-9]{1,19}) (-|[0-9]{1,19})\n");
    private static final Logger logger = Logs.getFileLogger("LinuxSystemUsage", Level.INFO, 3, 100_000);

    private LinuxSystemUsage() {}

    static SystemUsage.Sample collect(Instant sampledAt, Runnable checkpoint) throws InterruptedException {
        var load1 = readMetric("one-minute load average", checkpoint,
                () -> loadAverage(Files.readString(PROC.resolve("loadavg"))));
        var ram = readMetric("system RAM", checkpoint,
                () -> ramUsedRatio(Files.readAllLines(PROC.resolve("meminfo"))));
        var disk = readMetric("root filesystem", checkpoint,
                () -> diskUsedRatio(runCommand(List.of("/usr/bin/df", "-B1", "--output=size,used", "--", "/"),
                        COMMAND_TIMEOUT, checkpoint)));
        var javaRam = readMetric("Java RAM", checkpoint,
                () -> Math.multiplyExact(kibibytes(Files.readAllLines(PROC.resolve("self/smaps_rollup")), "Pss:"), 1024));
        var postgres = readMetric("PostgreSQL usage", checkpoint,
                () -> readPostgres(POSTGRES_SOCKET, POSTGRES_TIMEOUT, checkpoint));
        Long postgresRam = postgres == null ? null : postgres.ramBytes();
        Long postgresDirectory = postgres == null ? null : postgres.directoryBytes();
        return new SystemUsage.Sample(sampledAt, load1, ram, disk, javaRam, postgresRam,
                directoryBytes(SUPPLIERDB_HOME.resolve("AdsJSON"), checkpoint),
                directoryBytes(SUPPLIERDB_HOME.resolve("releases"), checkpoint),
                directoryBytes(SUPPLIERDB_HOME.resolve("tmp"), checkpoint),
                directoryBytes(SUPPLIERDB_HOME, checkpoint), postgresDirectory);
    }

    private static @Nullable Long directoryBytes(Path path, Runnable checkpoint) throws InterruptedException {
        return readMetric(path.toString(), checkpoint, () -> duBytes(
                runCommand(List.of("/usr/bin/du", "-s", "-B1", "--", path.toString()), COMMAND_TIMEOUT, checkpoint)));
    }

    static double loadAverage(String output) throws IOException {
        double value = Double.parseDouble(output.strip().split("\\s+", 2)[0]);
        if (!Double.isFinite(value) || value < 0) throw new IOException("Invalid Linux load average");
        return value;
    }

    static double ramUsedRatio(List<String> meminfo) throws IOException {
        long total = kibibytes(meminfo, "MemTotal:");
        long available = kibibytes(meminfo, "MemAvailable:");
        return usedRatio(total - available, total);
    }

    static long kibibytes(List<String> lines, String key) throws IOException {
        for (String line : lines) {
            if (!line.startsWith(key)) continue;
            String[] parts = line.substring(key.length()).strip().split("\\s+");
            if (parts.length == 2 && parts[1].equals("kB")) return nonnegativeLong(parts[0]);
            break;
        }
        throw new IOException("Missing or invalid Linux memory field " + key);
    }

    static double diskUsedRatio(String output) throws IOException {
        var lines = output.lines().toList();
        if (lines.size() == 2) {
            var fields = lines.get(1).strip().split("\\s+");
            if (fields.length == 2) return usedRatio(nonnegativeLong(fields[1]), nonnegativeLong(fields[0]));
        }
        throw new IOException("Unexpected df output");
    }

    private static double usedRatio(long used, long total) throws IOException {
        if (total <= 0 || used < 0 || used > total) throw new IOException("Invalid used or total capacity");
        return (double) used / total;
    }

    static long duBytes(String output) throws IOException {
        int separator = output.indexOf('\t');
        if (separator < 1 || output.lines().count() != 1) throw new IOException("Unexpected du output");
        return nonnegativeLong(output.substring(0, separator));
    }

    static String runCommand(List<String> command, Duration timeout, Runnable checkpoint)
            throws IOException, InterruptedException {
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("LC_ALL", "C");
        var process = builder.start();
        long deadline = System.nanoTime() + timeout.toNanos();
        try (var output = process.getInputStream()) {
            while (true) {
                checkpoint.run();
                long wait = waitMillis(deadline);
                if (wait == 0) throw new IOException(command.getFirst() + " timed out");
                if (process.waitFor(wait, TimeUnit.MILLISECONDS)) break;
            }
            if (process.exitValue() != 0) {
                throw new IOException(command.getFirst() + " exited with status " + process.exitValue());
            }
            // Both commands produce a small, fixed number of lines for one filesystem or directory.
            return new String(output.readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static PostgresUsage readPostgres(Path path, Duration timeout, Runnable checkpoint) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX); var selector = Selector.open()) {
            channel.configureBlocking(false);
            if (!channel.connect(UnixDomainSocketAddress.of(path))) {
                channel.register(selector, SelectionKey.OP_CONNECT);
                while (!channel.finishConnect()) awaitSocket(selector, deadline, checkpoint);
            }
            channel.register(selector, SelectionKey.OP_READ);
            var response = ByteBuffer.allocate(64);
            while (response.hasRemaining()) {
                checkpoint.run();
                int count = channel.read(response);
                if (count < 0) {
                    return parsePostgres(new String(response.array(), 0, response.position(), StandardCharsets.US_ASCII));
                }
                if (count == 0) awaitSocket(selector, deadline, checkpoint);
            }
            throw new IOException("PostgreSQL usage response is too long");
        }
    }

    private static void awaitSocket(Selector selector, long deadline, Runnable checkpoint) throws IOException {
        checkpoint.run();
        long wait = waitMillis(deadline);
        if (wait == 0) throw new IOException("PostgreSQL usage socket timed out");
        selector.select(wait);
        selector.selectedKeys().clear();
    }

    private static long waitMillis(long deadline) {
        long remaining = deadline - System.nanoTime();
        return remaining <= 0 ? 0 : Math.clamp(TimeUnit.NANOSECONDS.toMillis(remaining), 1, CHECKPOINT_MILLIS);
    }

    static PostgresUsage parsePostgres(String response) throws IOException {
        var fields = POSTGRES_REPORT.matcher(response);
        if (!fields.matches()) throw new IOException("Unexpected PostgreSQL usage response");
        return new PostgresUsage(nullableBytes(fields.group(1)), nullableBytes(fields.group(2)));
    }

    private static @Nullable Long nullableBytes(String value) throws IOException {
        return "-".equals(value) ? null : nonnegativeLong(value);
    }

    private static long nonnegativeLong(String value) throws IOException {
        try {
            long number = Long.parseLong(value);
            if (number >= 0) return number;
        } catch (NumberFormatException ignored) {
            // Treat malformed or overflowing system values as missing.
        }
        throw new IOException("Expected a nonnegative integer");
    }

    private static <T> @Nullable T readMetric(String label, Runnable checkpoint, MetricProbe<T> probe)
            throws InterruptedException {
        checkpoint.run();
        try {
            return probe.read();
        } catch (IOException | NumberFormatException | ArithmeticException e) {
            logger.log(Level.WARNING, "System usage for " + label + " is unavailable", e);
            return null;
        }
    }

    record PostgresUsage(@Nullable Long ramBytes, @Nullable Long directoryBytes) {}

    @FunctionalInterface
    private interface MetricProbe<T> {
        T read() throws IOException, InterruptedException;
    }
}

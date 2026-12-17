package ro.sellfluence.apphelper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LinuxSystemUsageTest {
    @Test
    void usesTheOneMinuteLoadAndCalculatesRatiosFromTotals() throws IOException {
        assertEquals(0.35, LinuxSystemUsage.loadAverage("0.35 1.18 0.92 2/156 229\n"));
        assertEquals(1951.0 / 3911.0, LinuxSystemUsage.ramUsedRatio(List.of(
                "MemTotal: 4004864 kB", "MemFree: 387174 kB", "MemAvailable: 2007040 kB")), 0.000001);
        assertEquals(16108748.0 / 19135360.0,
                LinuxSystemUsage.diskUsedRatio("  1B-blocks        Used\n19594608640 16495357952\n"), 0.000001);
        assertEquals(0.0, LinuxSystemUsage.diskUsedRatio("1B-blocks Used\n1024 0\n"));
        assertThrows(IOException.class, () -> LinuxSystemUsage.diskUsedRatio("1B-blocks Used\n0 0\n"));
        assertThrows(IOException.class, () -> LinuxSystemUsage.ramUsedRatio(List.of("MemTotal: 4096 kB")));
    }

    @Test
    void parsesAllocatedBytesAndKeepsPostgresFieldsIndependent() throws IOException {
        assertEquals(2048L, LinuxSystemUsage.kibibytes(List.of("Rss: 4096 kB", "Pss: 2048 kB"), "Pss:"));
        assertEquals(4096L, LinuxSystemUsage.duBytes("4096\t/var/lib/supplierdb/tmp\n"));
        assertEquals(new LinuxSystemUsage.PostgresUsage(null, 4096L), LinuxSystemUsage.parsePostgres("- 4096\n"));
        assertEquals(new LinuxSystemUsage.PostgresUsage(0L, null), LinuxSystemUsage.parsePostgres("0 -\n"));
        assertThrows(IOException.class, () -> LinuxSystemUsage.parsePostgres("12 34\n56 78\n"));
        assertThrows(IOException.class, () -> LinuxSystemUsage.parsePostgres("12 9999999999999999999\n"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void rejectsPartialOutputAndChecksForStopWhileACommandRuns() {
        assertThrows(IOException.class, () -> LinuxSystemUsage.runCommand(
                List.of("/bin/sh", "-c", "printf '4096\t/path\n'; exit 1"), Duration.ofSeconds(3), () -> {}));
        assertThrows(IOException.class, () -> LinuxSystemUsage.runCommand(
                List.of("/bin/sleep", "10"), Duration.ofMillis(50), () -> {}));

        var checkpoints = new AtomicInteger();
        assertThrows(CancellationException.class, () -> LinuxSystemUsage.runCommand(
                List.of("/bin/sleep", "10"), Duration.ofSeconds(3), () -> {
                    if (checkpoints.incrementAndGet() == 2) throw new CancellationException();
                }));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void readsTheFixedSocketResponseAndTimesOutWhileWaitingForData() throws Exception {
        var directory = Files.createTempDirectory(Path.of("/tmp"), "sdb-usage-");
        var socket = directory.resolve("probe.sock");
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            var sendReport = new FutureTask<Void>(() -> {
                try (var client = server.accept()) {
                    var report = ByteBuffer.wrap("2048 -\n".getBytes(StandardCharsets.US_ASCII));
                    while (report.hasRemaining()) client.write(report);
                }
                return null;
            });
            Thread.startVirtualThread(sendReport);
            assertEquals(new LinuxSystemUsage.PostgresUsage(2048L, null),
                    LinuxSystemUsage.readPostgres(socket, Duration.ofSeconds(3), () -> {}));
            sendReport.get(3, TimeUnit.SECONDS);

            assertThrows(IOException.class,
                    () -> LinuxSystemUsage.readPostgres(socket, Duration.ofMillis(50), () -> {}));
        } finally {
            Files.deleteIfExists(socket);
            Files.delete(directory);
        }
    }
}

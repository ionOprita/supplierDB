package ro.sellfluence.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RefreshSshTunnelTest {
    @TempDir
    Path temporary;

    @Test
    void opensItsOwnLoopbackForwardAndStopsTheProcessWhenTheRefreshFails() throws Exception {
        int port = availablePort();
        var executable = fakeSsh("echo supplierdb-refresh-ready\nexec sleep 60");
        var failure = assertThrows(IOException.class, () -> {
            try (var tunnel = RefreshSshTunnel.open(executable, port)) {
                tunnel.requireAlive();
                var args = Files.readAllLines(temporary.resolve("ssh.args"));
                assertEquals("supplierdb-refresh", args.getLast());
                assertEquals("127.0.0.1:" + port + ":127.0.0.1:5432", args.get(args.indexOf("-L") + 1));
                assertTrue(args.containsAll(List.of("BatchMode=yes", "ExitOnForwardFailure=yes",
                        "PermitLocalCommand=yes", "LocalCommand=echo supplierdb-refresh-ready")));
                throw new IOException("Synthetic database refresh failed");
            }
        });

        assertEquals("Synthetic database refresh failed", failure.getMessage());
        assertFalse(ProcessHandle.of(sshPid()).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void reportsAnEarlySshExitBeforeTheForwardBecomesReady() throws Exception {
        var executable = fakeSsh("exit 29");
        int port = availablePort();

        var failure = assertThrows(IOException.class, () -> RefreshSshTunnel.open(executable, port));

        assertTrue(failure.getMessage().contains("29"));
    }

    @Test
    void detectsLossOfTheOwnedTunnelAfterStartup() throws Exception {
        var executable = fakeSsh("echo supplierdb-refresh-ready\nexec sleep 60");
        try (var tunnel = RefreshSshTunnel.open(executable, availablePort())) {
            var process = ProcessHandle.of(sshPid()).orElseThrow();
            assertTrue(process.destroy());
            process.onExit().get(5, TimeUnit.SECONDS);

            assertThrows(IOException.class, tunnel::requireAlive);
        }
    }

    @Test
    void rejectsAnOccupiedPortBeforeLaunchingSsh() throws Exception {
        var executable = fakeSsh("exit 0");
        try (var occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            int port = occupied.getLocalPort();

            var failure = assertThrows(IOException.class, () -> RefreshSshTunnel.open(executable, port));

            assertTrue(failure.getMessage().contains(Integer.toString(port)));
            assertFalse(Files.exists(temporary.resolve("ssh.pid")));
        }
    }

    private Path fakeSsh(String action) throws IOException {
        var executable = temporary.resolve("ssh");
        Files.writeString(executable, """
                #!/bin/sh
                set -eu
                cd "$(dirname "$0")"
                echo "$$" > ssh.pid
                printf '%s\\n' "$@" > ssh.args
                """ + action + "\n");
        assertTrue(executable.toFile().setExecutable(true, true));
        return executable;
    }

    private long sshPid() throws IOException {
        return Long.parseLong(Files.readString(temporary.resolve("ssh.pid")).trim());
    }

    private static int availablePort() throws IOException {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        }
    }
}

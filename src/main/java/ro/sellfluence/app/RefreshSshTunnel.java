package ro.sellfluence.app;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Owns the SSH process and local port forward used by a VPS refresh. */
final class RefreshSshTunnel implements AutoCloseable {
    static final int LOCAL_PORT = 15432;
    private static final String SSH_HOST = "supplierdb-refresh";
    private static final String READY = "supplierdb-refresh-ready";
    private static final Duration START_TIMEOUT = Duration.ofSeconds(25);

    private final Path readinessFile;
    private final int localPort;
    private final Thread shutdownHook;
    private Process ssh;
    private boolean closed;

    private RefreshSshTunnel(Path readinessFile, int localPort) {
        this.readinessFile = readinessFile;
        this.localPort = localPort;
        shutdownHook = new Thread(this::stop, "RefreshLocalDB-SSH-shutdown");
    }

    static RefreshSshTunnel open() throws IOException, InterruptedException {
        System.out.println("Opening the " + SSH_HOST + " SSH tunnel on local port " + LOCAL_PORT + ".");
        return open(Path.of("ssh"), LOCAL_PORT);
    }

    static RefreshSshTunnel open(Path sshExecutable, int localPort) throws IOException, InterruptedException {
        try (var socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress("127.0.0.1", localPort));
        } catch (BindException e) {
            throw new IOException("Local port " + localPort + " is already in use for the refresh SSH tunnel", e);
        }

        var tunnel = new RefreshSshTunnel(Files.createTempFile("supplierdb-refresh-ssh-", ".ready"), localPort);
        try {
            Runtime.getRuntime().addShutdownHook(tunnel.shutdownHook);
            tunnel.start(sshExecutable);
            tunnel.awaitReady();
            return tunnel;
        } catch (IOException | InterruptedException | RuntimeException e) {
            tunnel.close();
            throw e;
        }
    }

    private synchronized void start(Path sshExecutable) throws IOException {
        if (closed) throw new IOException("Refresh stopped before the SSH tunnel started");
        // OpenSSH runs LocalCommand after binding its local forwards. ExitOnForwardFailure means
        // a competing listener cannot produce this process's readiness message.
        var builder = new ProcessBuilder(sshExecutable.toString(), "-n", "-N", "-T", "-S", "none",
                "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes", "-o", "ConnectTimeout=15",
                "-o", "ControlMaster=no", "-o", "ControlPersist=no", "-o", "ForkAfterAuthentication=no",
                "-o", "ClearAllForwardings=no",
                "-o", "GatewayPorts=no", "-o", "PermitLocalCommand=yes", "-o", "LocalCommand=echo " + READY,
                "-L", "127.0.0.1:" + localPort + ":127.0.0.1:5432", SSH_HOST)
                .redirectOutput(readinessFile.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        try {
            ssh = builder.start();
        } catch (IOException e) {
            throw new IOException("Cannot start OpenSSH for " + SSH_HOST, e);
        }
    }

    private void awaitReady() throws IOException, InterruptedException {
        long start = System.nanoTime();
        do {
            requireAlive();
            if (Files.readString(readinessFile).lines().anyMatch(READY::equals)) {
                requireAlive();
                return;
            }
            ssh.waitFor(100, TimeUnit.MILLISECONDS);
        } while (System.nanoTime() - start < START_TIMEOUT.toNanos());
        throw new IOException("SSH tunnel to " + SSH_HOST + " did not become ready on local port " + localPort);
    }

    void requireAlive() throws IOException {
        if (!ssh.isAlive()) {
            throw new IOException("SSH tunnel to " + SSH_HOST + " exited with status " + ssh.exitValue());
        }
    }

    @Override
    public void close() {
        stop();
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // Shutdown already started. The hook and this thread use the same cleanup.
        }
    }

    private synchronized void stop() {
        if (closed) return;
        closed = true;
        if (ssh != null && ssh.isAlive()) {
            ssh.destroy();
            try {
                if (!ssh.waitFor(3, TimeUnit.SECONDS)) {
                    ssh.destroyForcibly();
                    ssh.waitFor(3, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                ssh.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        try {
            Files.deleteIfExists(readinessFile);
        } catch (IOException e) {
            System.err.println("Could not remove the SSH readiness file: " + readinessFile);
        }
    }
}

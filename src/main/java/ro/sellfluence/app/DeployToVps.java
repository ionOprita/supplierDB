package ro.sellfluence.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** IntelliJ entry point for deploying the current committed revision to SiteBunker. */
public class DeployToVps {
    public static void main(String[] args) throws Exception {
        var script = Path.of("scripts", "deploy-to-vps.sh");
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException("Start DeployToVps from the supplierDB project directory.");
        }
        var command = new ArrayList<>(List.of("bash", script.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).inheritIO().start();
        var stop = new Thread(() -> {
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
        }, "DeployToVps-shutdown");
        Runtime.getRuntime().addShutdownHook(stop);
        int status = process.waitFor();
        Runtime.getRuntime().removeShutdownHook(stop);
        if (status != 0) System.exit(status);
    }
}

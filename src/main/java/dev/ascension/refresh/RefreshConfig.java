package dev.ascension.refresh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** Settings read from plugins/AscensionRefresh/refreshEnv.properties. */
public record RefreshConfig(String token, String owner, String repo, String branch,
                            String restartMode, String startCommand,
                            String pythonCommand, int countdownSeconds) {

    public static final String TEMPLATE = """
            # GitHub Personal Access Token (fine-grained: repo access + "Contents: Read-only")
            github.token=PASTE_YOUR_PAT_HERE
            github.owner=Gradyc01
            github.repo=AscensionJar
            # Leave blank to use the repository's default branch
            github.branch=

            # ---- Updater (stops the server, swaps jars, restarts) ----
            # spawn = the updater script starts the server again itself
            # none  = the script only swaps the files (something else must restart the server)
            updater.restart.mode=spawn
            # Command used to start the server again (run from the server folder).
            # Blank = auto-detect from the running JVM (best effort, no screen/tmux).
            # Examples:  ./start.sh
            #            screen -dmS mc ./start.sh
            #            java -Xmx4G -jar paper.jar nogui
            updater.start.command=
            # Blank = "python" on Windows, "python3" elsewhere
            updater.python.command=
            # Seconds of warning before the server stops (/refresh cancel aborts)
            updater.countdown.seconds=10
            """;

    public static RefreshConfig load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("refreshEnv.properties not found at " + file);
        }
        Properties p = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            p.load(reader);
        }
        String token = p.getProperty("github.token", "").trim();
        if (token.isEmpty() || token.startsWith("PASTE_")) {
            throw new IOException("github.token is not set in refreshEnv.properties");
        }
        int countdown;
        try {
            countdown = Math.max(0, Integer.parseInt(p.getProperty("updater.countdown.seconds", "10").trim()));
        } catch (NumberFormatException e) {
            throw new IOException("updater.countdown.seconds must be a whole number");
        }
        String mode = p.getProperty("updater.restart.mode", "spawn").trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("spawn") && !mode.equals("none")) {
            throw new IOException("updater.restart.mode must be 'spawn' or 'none'");
        }
        return new RefreshConfig(
                token,
                p.getProperty("github.owner", "Gradyc01").trim(),
                p.getProperty("github.repo", "AscensionJar").trim(),
                p.getProperty("github.branch", "").trim(),
                mode,
                p.getProperty("updater.start.command", "").trim(),
                p.getProperty("updater.python.command", "").trim(),
                countdown);
    }
}

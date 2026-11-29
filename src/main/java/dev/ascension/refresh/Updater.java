package dev.ascension.refresh;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Stages files and launches the detached Python updater (see resources/updater.py). */
final class Updater {

    record Entry(String staged, String target) {}

    /** Either a shell command line or an argv list. */
    record StartSpec(String shell, List<String> argv) {}

    private Updater() {}

    static Path dir(RefreshPlugin plugin) {
        return plugin.getDataFolder().toPath().resolve("updater");
    }

    /** Returns an empty staging directory. */
    static Path freshStagingDir(RefreshPlugin plugin) throws IOException {
        Path staging = dir(plugin).resolve("staging");
        deleteRecursively(staging);
        Files.createDirectories(staging);
        return staging;
    }

    static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> st = Files.walk(p)) {
            for (Path f : st.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
        }
    }

    private static List<String> pythonCmd(RefreshConfig cfg) {
        String c = cfg.pythonCommand();
        if (c.isEmpty()) {
            boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            c = win ? "python" : "python3";
        }
        return new ArrayList<>(List.of(c.split("\\s+")));
    }

    /** Fails early (before anything is downloaded) if the updater could not work. */
    static void preflight(RefreshConfig cfg) throws IOException, InterruptedException {
        List<String> cmd = pythonCmd(cfg);
        cmd.add("--version");
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                throw new IOException("Python check failed (" + String.join(" ", cmd) + ")");
            }
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("Python check")) throw e;
            throw new IOException("Python not found (tried '" + pythonCmd(cfg).get(0)
                    + "'). Install Python 3 or set updater.python.command.");
        }
        resolveStart(cfg); // throws if it cannot be determined
    }

    /** Null when restart.mode=none. */
    static StartSpec resolveStart(RefreshConfig cfg) throws IOException {
        if (cfg.restartMode().equals("none")) return null;
        if (!cfg.startCommand().isEmpty()) return new StartSpec(cfg.startCommand(), null);
        ProcessHandle.Info info = ProcessHandle.current().info();
        if (info.command().isPresent() && info.arguments().isPresent() && info.arguments().get().length > 0) {
            List<String> argv = new ArrayList<>();
            argv.add(info.command().get());
            argv.addAll(List.of(info.arguments().get()));
            return new StartSpec(null, argv);
        }
        if (info.commandLine().isPresent()) return new StartSpec(info.commandLine().get(), null);
        throw new IOException("Could not auto-detect how the server was started. Set updater.start.command.");
    }

    /** Writes the script + manifest and starts the updater. Call right before shutting the server down. */
    static void launch(RefreshPlugin plugin, RefreshConfig cfg, Path staging, List<Entry> entries)
            throws IOException, InterruptedException {
        Path dir = dir(plugin);
        Files.createDirectories(dir);
        Path script = dir.resolve("updater.py");
        try (InputStream in = plugin.getResource("updater.py")) {
            if (in == null) throw new IOException("updater.py is missing from the plugin jar");
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }

        JsonObject m = new JsonObject();
        m.addProperty("pid", ProcessHandle.current().pid());
        m.addProperty("wait_timeout", 180);
        m.addProperty("working_dir", plugin.serverRoot().toString());
        m.addProperty("restart_mode", cfg.restartMode());
        m.addProperty("staging_dir", staging.toString());
        StartSpec start = resolveStart(cfg);
        if (start != null) {
            if (start.shell() != null) m.addProperty("start_command", start.shell());
            else {
                JsonArray a = new JsonArray();
                start.argv().forEach(a::add);
                m.add("start_argv", a);
            }
        }
        JsonArray arr = new JsonArray();
        for (Entry e : entries) {
            JsonObject o = new JsonObject();
            o.addProperty("staged", e.staged());
            o.addProperty("target", e.target());
            arr.add(o);
        }
        m.add("entries", arr);
        Path manifest = dir.resolve("manifest.json");
        Files.writeString(manifest, new GsonBuilder().setPrettyPrinting().create().toJson(m));

        List<String> cmd = pythonCmd(cfg);
        cmd.add(script.toString());
        cmd.add(manifest.toString());
        File bootLog = dir.resolve("bootstrap.log").toFile();
        Process p = new ProcessBuilder(cmd)
                .directory(plugin.serverRoot().toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(bootLog))
                .start();
        p.getOutputStream().close();
        // The script should stay alive waiting for us to exit; if it died already, do NOT shut the server down.
        if (p.waitFor(2, TimeUnit.SECONDS)) {
            throw new IOException("Updater script exited immediately (code " + p.exitValue()
                    + "). See plugins/AscensionRefresh/updater/bootstrap.log");
        }
    }
}

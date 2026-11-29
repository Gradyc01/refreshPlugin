package dev.ascension.refresh;

import dev.ascension.refresh.GitHubClient.RepoFile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * /refresh                              -> stage every matching jar from the repo, then stop/update/restart
 * /refresh <server_path> <github_path>  -> stage one file replacement, then stop/update/restart
 * /refresh cancel                       -> abort during the restart countdown
 */
public final class RefreshCommand implements TabExecutor {

    private final RefreshPlugin plugin;

    RefreshCommand(RefreshPlugin plugin) {
        this.plugin = plugin;
    }

    /** State of one /refresh run. */
    private static final class Run {
        final CommandSender sender;
        final GitHubClient gh;
        final Path staging;
        final List<Updater.Entry> staged = new ArrayList<>();
        int warned, failed;

        Run(CommandSender sender, GitHubClient gh, Path staging) {
            this.sender = sender;
            this.gh = gh;
            this.staging = staging;
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("cancel")) {
            if (plugin.countingDown.get()) {
                plugin.cancelRequested.set(true);
                msg(sender, NamedTextColor.GREEN, "Cancelling the restart...");
            } else {
                msg(sender, NamedTextColor.RED, "No restart is pending.");
            }
            return true;
        }
        if (args.length != 0 && args.length != 2) {
            msg(sender, NamedTextColor.RED, "Usage: /" + label + "   |   /" + label
                    + " <server_file_path> <github_file_path>   |   /" + label + " cancel");
            return true;
        }
        if (!plugin.busy.compareAndSet(false, true)) {
            msg(sender, NamedTextColor.RED, "Another refresh operation is still running.");
            return true;
        }
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try {
                execute(sender, args);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                msg(sender, NamedTextColor.RED, "Refresh failed: " + e.getMessage());
                plugin.getLogger().warning("Refresh failed: " + e);
            } finally {
                plugin.busy.set(false);
            }
        });
        return true;
    }

    private void execute(CommandSender s, String[] args) throws Exception {
        RefreshConfig cfg = RefreshConfig.load(plugin.envFile());
        Updater.preflight(cfg);
        Run r = new Run(s, new GitHubClient(cfg, plugin.getLogger()), Updater.freshStagingDir(plugin));

        if (args.length == 0) stageAll(r);
        else stageSingle(r, args[0], args[1]);

        msg(s, r.failed > 0 ? NamedTextColor.RED : NamedTextColor.AQUA,
                "Staged " + r.staged.size() + " file(s), " + r.warned + " warning(s), " + r.failed + " failed.");

        if (r.staged.isEmpty()) {
            Updater.deleteRecursively(r.staging);
            msg(s, NamedTextColor.GRAY, "Nothing to update - server left running.");
            return;
        }
        if (!countdown(s, cfg.countdownSeconds())) {
            Updater.deleteRecursively(r.staging);
            Bukkit.broadcast(Component.text("Server restart cancelled.", NamedTextColor.GREEN));
            return;
        }
        try {
            Updater.launch(plugin, cfg, r.staging, r.staged);
        } catch (IOException e) {
            Updater.deleteRecursively(r.staging);
            msg(s, NamedTextColor.RED, "Could not start the updater, server NOT stopped: " + e.getMessage());
            plugin.getLogger().warning("Updater launch failed: " + e);
            return;
        }
        plugin.getLogger().info("Updater started; shutting the server down to apply " + r.staged.size() + " file(s).");
        Bukkit.broadcast(Component.text("Stopping server to apply updates...", NamedTextColor.YELLOW));
        Bukkit.getGlobalRegionScheduler().execute(plugin, Bukkit::shutdown);
    }

    /** @return true to proceed, false if cancelled. */
    private boolean countdown(CommandSender s, int seconds) throws InterruptedException {
        plugin.cancelRequested.set(false);
        plugin.countingDown.set(true);
        try {
            if (seconds > 0) {
                Bukkit.broadcast(Component.text("Server restarting in " + seconds
                        + "s to apply plugin updates. (/refresh cancel to abort)", NamedTextColor.YELLOW));
            }
            for (int left = seconds; left > 0; left--) {
                if (plugin.cancelRequested.get()) return false;
                if (left <= 5 && left != seconds) {
                    Bukkit.broadcast(Component.text("Restarting in " + left + "...", NamedTextColor.YELLOW));
                }
                Thread.sleep(1000);
            }
            return !plugin.cancelRequested.get();
        } finally {
            plugin.countingDown.set(false);
        }
    }

    private void stageAll(Run r) throws IOException, InterruptedException {
        msg(r.sender, NamedTextColor.GRAY, "Fetching file list from GitHub...");
        List<RepoFile> all = r.gh.listFiles();
        plugin.cachedRepoPaths = all.stream().map(RepoFile::path).toList();

        Map<String, Path> serverJars = new HashMap<>();
        try (Stream<Path> st = Files.list(plugin.pluginsDir())) {
            st.filter(Files::isRegularFile)
                    .filter(p -> isJar(p.getFileName().toString()))
                    .forEach(p -> serverJars.put(key(p.getFileName().toString()), p));
        }

        Set<String> seen = new HashSet<>();
        for (RepoFile f : all) {
            if (!isJar(f.name())) continue;
            String k = key(f.name());
            if (!seen.add(k)) {
                warn(r, "Duplicate name in repo, skipped: " + f.path());
                continue;
            }
            Path target = serverJars.get(k);
            if (target == null) {
                warn(r, "No matching file on server for " + f.path());
                continue;
            }
            stage(r, f.path(), target);
        }
    }

    private void stageSingle(Run r, String serverArg, String githubArg) throws IOException, InterruptedException {
        Path target = plugin.serverRoot().resolve(serverArg).normalize();
        if (!target.startsWith(plugin.pluginsDir())) {
            msg(r.sender, NamedTextColor.RED, "Server path must be inside the plugins folder (e.g. plugins/MyPlugin.jar).");
            r.failed++;
            return;
        }
        if (!Files.isRegularFile(target)) {
            warn(r, "File not found on server: " + serverArg);
            return;
        }
        String ghPath = githubArg.startsWith("/") ? githubArg.substring(1) : githubArg;
        List<RepoFile> all = r.gh.listFiles();
        plugin.cachedRepoPaths = all.stream().map(RepoFile::path).toList();
        if (all.stream().noneMatch(f -> f.path().equals(ghPath))) {
            warn(r, "File not found in GitHub repo: " + ghPath);
            return;
        }
        stage(r, ghPath, target);
    }

    private void stage(Run r, String repoPath, Path target) throws InterruptedException {
        Path dest = r.staging.resolve(r.staged.size() + ".staged");
        try {
            r.gh.fetch(repoPath, dest, isJar(target.getFileName().toString()));
            r.staged.add(new Updater.Entry(dest.toString(), target.toString()));
            msg(r.sender, NamedTextColor.GREEN, "Staged " + target.getFileName() + "  <-  " + repoPath);
        } catch (IOException e) {
            r.failed++;
            msg(r.sender, NamedTextColor.RED, "Failed " + repoPath + ": " + e.getMessage());
            try {
                Files.deleteIfExists(dest);
            } catch (IOException ignored) {
            }
        }
    }

    private void warn(Run r, String text) {
        r.warned++;
        msg(r.sender, NamedTextColor.YELLOW, "[WARN] " + text);
        plugin.getLogger().warning(text);
    }

    private static void msg(CommandSender s, TextColor color, String text) {
        s.sendMessage(Component.text(text, color));
    }

    private static boolean isJar(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String label, String[] args) {
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            if ("cancel".startsWith(prefix)) out.add("cancel");
            Path root = plugin.serverRoot();
            try (Stream<Path> st = Files.walk(plugin.pluginsDir(), 3)) {
                st.filter(Files::isRegularFile)
                        .filter(p -> isJar(p.getFileName().toString()))
                        .map(p -> root.relativize(p).toString().replace('\\', '/'))
                        .filter(p -> p.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .sorted().limit(50).forEach(out::add);
            } catch (IOException ignored) {
            }
            return out;
        }
        if (args.length == 2) {
            return plugin.cachedRepoPaths.stream()
                    .filter(p -> p.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .limit(50).toList();
        }
        return List.of();
    }
}

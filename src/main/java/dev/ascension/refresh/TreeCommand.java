package dev.ascension.refresh;

import dev.ascension.refresh.GitHubClient.RepoFile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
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
 * /refreshtree [github|server|both] [all]
 * Prints the file trees; clicking a path copies it to the clipboard.
 * By default only .jar files (and the folders containing them) are shown; add "all" to show everything.
 */
public final class TreeCommand implements TabExecutor {

    private static final int MAX_LINES = 300;
    private final RefreshPlugin plugin;

    TreeCommand(RefreshPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String which = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "both";
        boolean showAll = Arrays.stream(args).anyMatch(a -> a.equalsIgnoreCase("all"));
        if (which.equals("all")) which = "both";
        if (!List.of("github", "server", "both").contains(which)) {
            sender.sendMessage(Component.text("Usage: /" + label + " [github|server|both] [all]", NamedTextColor.RED));
            return true;
        }
        if (!plugin.busy.compareAndSet(false, true)) {
            sender.sendMessage(Component.text("Another operation is still running.", NamedTextColor.RED));
            return true;
        }
        final String target = which;
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try {
                if (!target.equals("github")) {
                    render(sender, "Server (paths relative to server root)", serverPaths(showAll));
                }
                if (!target.equals("server")) {
                    RefreshConfig cfg = RefreshConfig.load(plugin.envFile());
                    List<RepoFile> files = new GitHubClient(cfg, plugin.getLogger()).listFiles();
                    plugin.cachedRepoPaths = files.stream().map(RepoFile::path).toList();
                    render(sender, "GitHub: " + cfg.owner() + "/" + cfg.repo(),
                            files.stream().map(RepoFile::path)
                                    .filter(p -> showAll || p.toLowerCase(Locale.ROOT).endsWith(".jar"))
                                    .toList());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                sender.sendMessage(Component.text("Tree failed: " + e.getMessage(), NamedTextColor.RED));
            } finally {
                plugin.busy.set(false);
            }
        });
        return true;
    }

    private List<String> serverPaths(boolean showAll) throws IOException {
        Path root = plugin.serverRoot();
        try (Stream<Path> st = Files.walk(plugin.pluginsDir())) {
            return st.filter(Files::isRegularFile)
                    .filter(p -> showAll || p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
        }
    }

    private static void render(CommandSender s, String title, List<String> paths) {
        s.sendMessage(Component.text("== " + title + " - " + paths.size() + " file(s) ==",
                NamedTextColor.AQUA, TextDecoration.BOLD));
        List<String> prevDirs = List.of();
        int lines = 0;
        for (String p : paths) {
            String[] parts = p.split("/");
            int depth = parts.length - 1;
            int common = 0;
            while (common < prevDirs.size() && common < depth && prevDirs.get(common).equals(parts[common])) common++;
            for (int d = common; d < depth; d++) {
                s.sendMessage(line("  ".repeat(d) + parts[d] + "/",
                        String.join("/", Arrays.copyOfRange(parts, 0, d + 1)), NamedTextColor.GOLD));
                lines++;
            }
            s.sendMessage(line("  ".repeat(depth) + parts[depth], p, NamedTextColor.GREEN));
            lines++;
            prevDirs = new ArrayList<>(Arrays.asList(parts).subList(0, depth));
            if (lines >= MAX_LINES) {
                s.sendMessage(Component.text("... output truncated at " + MAX_LINES + " lines.", NamedTextColor.GRAY));
                return;
            }
        }
    }

    private static Component line(String label, String copyText, TextColor color) {
        return Component.text(label, color)
                .clickEvent(ClickEvent.copyToClipboard(copyText))
                .hoverEvent(Component.text("Click to copy: " + copyText, NamedTextColor.GRAY));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String label, String[] args) {
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> opts = args.length == 1 ? List.of("github", "server", "both", "all") : List.of("all");
        return opts.stream().filter(o -> o.startsWith(prefix)).toList();
    }
}

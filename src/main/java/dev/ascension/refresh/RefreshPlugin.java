package dev.ascension.refresh;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RefreshPlugin extends JavaPlugin {

    /** Prevents overlapping refresh/tree operations. */
    final AtomicBoolean busy = new AtomicBoolean();
    /** True while the restart countdown is running. */
    final AtomicBoolean countingDown = new AtomicBoolean();
    /** Set by /refresh cancel during the countdown. */
    final AtomicBoolean cancelRequested = new AtomicBoolean();
    /** Last known GitHub file list, used for tab completion. */
    volatile List<String> cachedRepoPaths = List.of();

    @Override
    public void onEnable() {
        Path env = envFile();
        try {
            Files.createDirectories(env.getParent());
            if (!Files.exists(env)) {
                Files.writeString(env, RefreshConfig.TEMPLATE);
                try {
                    Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {
                    // non-POSIX filesystem (Windows)
                }
                getLogger().warning("Created refreshEnv.properties - put your GitHub PAT in it.");
            }
        } catch (IOException e) {
            getLogger().severe("Could not create refreshEnv.properties: " + e.getMessage());
        }

        var refresh = new RefreshCommand(this);
        var tree = new TreeCommand(this);
        getCommand("refresh").setExecutor(refresh);
        getCommand("refresh").setTabCompleter(refresh);
        getCommand("refreshtree").setExecutor(tree);
        getCommand("refreshtree").setTabCompleter(tree);
    }

    Path envFile() {
        return getDataFolder().toPath().resolve("refreshEnv.properties");
    }

    Path pluginsDir() {
        return getDataFolder().getParentFile().toPath().toAbsolutePath().normalize();
    }

    Path serverRoot() {
        return pluginsDir().getParent();
    }
}

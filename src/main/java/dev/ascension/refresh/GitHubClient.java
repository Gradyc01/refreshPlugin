package dev.ascension.refresh;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Logger;
import java.util.zip.ZipFile;

/** Minimal GitHub REST client (private repo access through a PAT). Blocking: call off the main thread. */
public final class GitHubClient {

    public record RepoFile(String path, long size) {
        public String name() {
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final RefreshConfig cfg;
    private final Logger log;
    private String branch;

    public GitHubClient(RefreshConfig cfg, Logger log) {
        this.cfg = cfg;
        this.log = log;
        this.branch = cfg.branch().isEmpty() ? null : cfg.branch();
    }

    private HttpRequest.Builder request(String url, String accept) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("Authorization", "Bearer " + cfg.token())
                .header("Accept", accept)
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "AscensionRefresh");
    }

    private String api(String suffix) {
        return "https://api.github.com/repos/" + cfg.owner() + "/" + cfg.repo() + suffix;
    }

    private static void check(int status, String what) throws IOException {
        if (status >= 200 && status < 300) return;
        String hint = switch (status) {
            case 401 -> "token is invalid or expired";
            case 403 -> "forbidden - token lacks permission, or rate limit hit";
            case 404 -> "not found - check owner/repo/branch/path, and that the token can access the private repo";
            default -> "unexpected response";
        };
        throw new IOException("GitHub " + what + " failed (HTTP " + status + "): " + hint);
    }

    private JsonObject getJson(String url, String what) throws IOException, InterruptedException {
        HttpResponse<String> res = HTTP.send(
                request(url, "application/vnd.github+json").GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        check(res.statusCode(), what);
        return JsonParser.parseString(res.body()).getAsJsonObject();
    }

    private synchronized String branch() throws IOException, InterruptedException {
        if (branch == null) {
            branch = getJson(api(""), "repository lookup").get("default_branch").getAsString();
        }
        return branch;
    }

    /** Lists every file (blob) in the repo, sorted by path. */
    public List<RepoFile> listFiles() throws IOException, InterruptedException {
        String b = URLEncoder.encode(branch(), StandardCharsets.UTF_8);
        JsonObject root = getJson(api("/git/trees/" + b + "?recursive=1"), "tree listing");
        if (root.has("truncated") && root.get("truncated").getAsBoolean()) {
            log.warning("GitHub tree listing was truncated; some files may be missing.");
        }
        List<RepoFile> files = new ArrayList<>();
        for (JsonElement el : root.getAsJsonArray("tree")) {
            JsonObject o = el.getAsJsonObject();
            if ("blob".equals(o.get("type").getAsString())) {
                files.add(new RepoFile(o.get("path").getAsString(),
                        o.has("size") ? o.get("size").getAsLong() : -1));
            }
        }
        files.sort(Comparator.comparing(RepoFile::path, String.CASE_INSENSITIVE_ORDER));
        return files;
    }

    /** Downloads a repo file to {@code dest} (overwriting). For jars, verifies the result is a valid zip. */
    public void fetch(String repoPath, Path dest, boolean validateJar) throws IOException, InterruptedException {
        StringBuilder enc = new StringBuilder();
        for (String seg : repoPath.split("/")) {
            if (!enc.isEmpty()) enc.append('/');
            enc.append(URLEncoder.encode(seg, StandardCharsets.UTF_8).replace("+", "%20"));
        }
        String url = api("/contents/" + enc + "?ref=" + URLEncoder.encode(branch(), StandardCharsets.UTF_8));

        HttpResponse<InputStream> res = HTTP.send(
                request(url, "application/vnd.github.raw+json").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = res.body()) {
            check(res.statusCode(), "download of " + repoPath);
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
        }
        if (validateJar) {
            try (ZipFile ignored = new ZipFile(dest.toFile())) {
                // opening succeeds only for a valid jar/zip
            } catch (IOException e) {
                Files.deleteIfExists(dest);
                throw new IOException("Downloaded " + repoPath + " is not a valid jar", e);
            }
        }
    }
}

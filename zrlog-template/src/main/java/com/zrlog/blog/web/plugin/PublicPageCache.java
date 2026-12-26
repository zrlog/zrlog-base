package com.zrlog.blog.web.plugin;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.hibegin.common.util.LoggerUtil;
import com.hibegin.http.server.api.HttpRequest;
import com.zrlog.business.plugin.StaticGenerationBudget;
import com.zrlog.business.plugin.StaticSitePlugin;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Only HTML installed by this instance belongs to the public page cache. */
final class PublicPageCache {
    private static final Logger LOGGER = LoggerUtil.getLogger(PublicPageCache.class);
    private static final String GENERATION = PublicPageCache.class.getName();
    private Map<Path, byte[]> pages = new HashMap<>();
    private final Set<Path> retired = new HashSet<>();
    private volatile Object generation = new Object();
    private String revision;

    synchronized Set<Path> paths() {
        return Set.copyOf(pages.keySet());
    }

    synchronized boolean matches(String current) {
        return current != null && current.equals(revision);
    }

    synchronized void invalidate() {
        generation = new Object();
        revision = null;
        retired.addAll(pages.keySet());
        pages.clear();
        removeRetired();
    }

    private void removeRetired() {
        var pending = retired.iterator();
        while (pending.hasNext()) {
            Path page = pending.next();
            try {
                Files.deleteIfExists(page);
                pending.remove();
            } catch (IOException failure) {
                LOGGER.warning(
                        "Could not remove retired page " + page + ": " + failure.getMessage());
            }
        }
    }

    synchronized Object begin(String current) {
        if (!Objects.equals(current, revision)) {
            invalidate();
            revision = current;
        }
        return generation;
    }

    byte[] read(HttpRequest request, Path path, Supplier<String> visibility) {
        Object before = generation;
        String current = visibility.get();
        byte[] expected;
        synchronized (this) {
            // A slow revision check must not retire a newer publication.
            if (generation != before) return null;
            Object ticket = begin(current);
            if (current == null) return null;
            request.getAttr().put(GENERATION, ticket);
            expected = pages.get(path);
        }
        if (expected == null) return null;
        try {
            byte[] bytes = Files.readAllBytes(path);
            if (!MessageDigest.isEqual(expected, digest(bytes))) return null;
            synchronized (this) {
                return pages.get(path) == expected ? bytes : null;
            }
        } catch (IOException missing) {
            return null;
        }
    }

    void write(HttpRequest request, Path path, String html) {
        Object ticket = request.getAttr().get(GENERATION);
        if (ticket == null) return;
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        byte[] expected = digest(bytes);
        try {
            Files.createDirectories(path.getParent());
            Path temp = Files.createTempFile(path.getParent(), ".page-", ".tmp");
            try {
                Files.write(temp, bytes);
                synchronized (this) {
                    if (ticket != generation) return;
                    Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING);
                    retired.remove(path);
                    pages.put(path, expected);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException failure) {
            LOGGER.warning("Could not cache page " + path + ": " + failure.getMessage());
        }
    }

    String publish(
            Object ticket,
            Map<Path, Path> staged,
            StaticGenerationBudget budget,
            StaticSitePlugin.Publication publication)
            throws IOException {
        Map<Path, byte[]> next = new HashMap<>();
        for (var page : staged.entrySet()) {
            if (budget != null) budget.check();
            next.put(page.getKey(), digest(Files.readAllBytes(page.getValue())));
        }
        synchronized (this) {
            if (generation != ticket)
                throw new IOException("Public pages changed during generation");
            String version = publication.install();
            pages = next;
            generation = new Object();
            retired.removeAll(next.keySet());
            removeRetired();
            return version;
        }
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

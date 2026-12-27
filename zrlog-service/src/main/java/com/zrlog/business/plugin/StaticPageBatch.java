package com.zrlog.business.plugin;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Keep the previous pages visible until every render and link traversal has succeeded. */
final class StaticPageBatch implements AutoCloseable {
    final StaticRenderContext context = new StaticRenderContext();
    private final Map<Path, Path> staged = new LinkedHashMap<>();
    private final Map<Path, Path> previous = new LinkedHashMap<>();
    private final Path directory;
    private final StaticSitePlugin plugin;
    private volatile boolean cancelled;
    private boolean committed;
    long installedAt;

    void checkRunning() {
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new CancellationException("Static generation interrupted");
    }

    void await(CompletableFuture<Void> pages) throws ExecutionException, InterruptedException {
        try {
            pages.get();
        } catch (InterruptedException interrupted) {
            // Stop queued pages and let in-flight writers close before removing the staging
            // directory.
            cancelled = true;
            pages.exceptionally(failure -> null).join();
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    StaticPageBatch(StaticSitePlugin plugin) throws IOException {
        this.plugin = plugin;
        Path parent = plugin.getCacheFile(plugin.getVersionFileName()).toPath().getParent();
        Files.createDirectories(parent);
        directory = Files.createTempDirectory(parent, ".render-");
    }

    synchronized File stage(File destination) {
        checkRunning();
        Path target = destination.toPath().toAbsolutePath().normalize();
        Path path = directory.resolve("page-" + staged.size() + "-" + target.getFileName());
        if (staged.putIfAbsent(target, path) != null)
            throw new IllegalStateException("Duplicate static output " + target);
        return path.toFile();
    }

    Map<Path, Path> stagedPages() {
        return java.util.Collections.unmodifiableMap(staged);
    }

    void install(StaticGenerationBudget budget) throws IOException {
        for (var entry : staged.entrySet()) {
            if (budget != null) budget.check();
            if (Thread.currentThread().isInterrupted())
                throw new IOException("Static installation interrupted");
            Path target = entry.getKey();
            Files.createDirectories(target.getParent());
            Path backup = null;
            if (Files.exists(target)) {
                if (!Files.isRegularFile(target))
                    throw new IOException("Invalid static output " + target);
                backup = directory.resolve("previous-" + previous.size());
                try {
                    Files.createLink(backup, target);
                } catch (IOException | UnsupportedOperationException unsupported) {
                    Files.copy(target, backup);
                }
            }
            Files.move(entry.getValue(), target, ATOMIC_MOVE, REPLACE_EXISTING);
            previous.put(target, backup);
        }
        var files = new ArrayList<File>();
        staged.keySet().forEach(path -> files.add(path.toFile()));
        plugin.getCacheFiles().addAll(files);
        for (Path old : plugin.publishedPages()) {
            checkRunning();
            if (budget != null) budget.check();
            if (staged.containsKey(old) || !Files.isRegularFile(old)) continue;
            Path backup = directory.resolve("previous-" + previous.size());
            Files.move(old, backup, ATOMIC_MOVE);
            previous.put(old, backup);
        }
        installedAt = System.currentTimeMillis();
    }

    void commit() {
        committed = true;
        plugin.publishedPages(java.util.Set.copyOf(staged.keySet()));
    }

    void rollback() throws IOException {
        IOException rollback = null;
        for (var entry : previous.entrySet()) {
            try {
                if (entry.getValue() == null) Files.deleteIfExists(entry.getKey());
                else Files.move(entry.getValue(), entry.getKey(), ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (IOException failure) {
                if (rollback == null) rollback = failure;
                else rollback.addSuppressed(failure);
            }
        }
        plugin.getCacheFiles()
                .removeIf(file -> previous.containsKey(file.toPath().toAbsolutePath().normalize()));
        plugin.getHandleStatusPageMap()
                .replaceAll((key, state) -> StaticSitePlugin.HandleState.RE_FETCH);
        previous.clear();
        if (rollback != null) throw rollback;
    }

    @Override
    public void close() throws IOException {
        if (!committed && !previous.isEmpty()) rollback();
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) Files.deleteIfExists(path);
        }
        Files.delete(directory);
    }
}

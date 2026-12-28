package com.zrlog.business.plugin;

import static com.zrlog.plugin.BaseStaticSitePlugin.isStaticPluginRequest;

import com.hibegin.common.util.IOUtil;
import com.hibegin.common.util.LoggerUtil;
import com.hibegin.common.util.SecurityUtils;
import com.hibegin.common.util.StringUtils;
import com.hibegin.common.util.http.HttpUtil;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.util.PathUtil;
import com.zrlog.business.plugin.type.StaticSiteType;
import com.zrlog.common.Constants;
import com.zrlog.common.vo.PublicWebSiteInfo;
import com.zrlog.data.cache.CacheServiceImpl;
import com.zrlog.plugin.BaseStaticSitePlugin;
import com.zrlog.util.I18nUtil;
import java.io.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.logging.Logger;

public interface StaticSitePlugin extends BaseStaticSitePlugin {

    Logger LOGGER = LoggerUtil.getLogger(StaticSitePlugin.class);

    static String getSuffix(HttpRequest request, boolean staticHtml) {
        if (isStaticPluginRequest(request) || staticHtml) {
            return ".html";
        }
        return "";
    }

    static boolean isDisabled(boolean staticHtml, String host) {
        return !staticHtml || StringUtils.isEmpty(host);
    }

    /** Implementations must complete their owned work before returning and propagate failures. */
    default boolean startWithinBudget(StaticGenerationBudget budget) throws Exception {
        throw new UnsupportedOperationException(
                "Static generation does not support an execution budget");
    }

    default void saveToCacheFolderWithinBudget(
            InputStream input, String uri, StaticGenerationBudget budget) throws IOException {
        try (InputStream source = input) {
            budget.check();
            if (!isStaticHtmlEnabled()) return;
            File file = getCacheFile(uri);
            java.nio.file.Files.createDirectories(file.toPath().getParent());
            try (OutputStream output = new FileOutputStream(file)) {
                budget.copy(source, output);
            }
            budget.check();
            getCacheFiles().add(file);
        }
    }

    default void copyResourceWithinBudget(String name, StaticGenerationBudget budget)
            throws IOException {
        budget.check();
        InputStream source = CacheServiceImpl.class.getResourceAsStream(name);
        if (source == null) throw new IOException("Missing static resource");
        saveToCacheFolderWithinBudget(source, name, budget);
    }

    default void faviconWithinBudget(
            String value, String path, boolean cache, StaticGenerationBudget budget)
            throws IOException {
        budget.check();
        if (StringUtils.isEmpty(value)) {
            copyResourceWithinBudget(path, budget);
            return;
        }
        byte[] bytes;
        try {
            bytes =
                    Base64.getDecoder()
                            .decode(
                                    value.contains(",")
                                            ? value.substring(value.indexOf(',') + 1)
                                            : value);
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid favicon data", error);
        }
        File file = PathUtil.getStaticFile(path);
        java.nio.file.Files.createDirectories(file.toPath().getParent());
        try (OutputStream output = new FileOutputStream(file)) {
            budget.copy(new ByteArrayInputStream(bytes), output);
        }
        if (cache) saveToCacheFolderWithinBudget(new ByteArrayInputStream(bytes), path, budget);
        budget.check();
    }

    default String getSiteVersionWithinBudget(StaticGenerationBudget budget) throws IOException {
        StringBuilder hashes = new StringBuilder();
        for (File file : new TreeSet<>(getCacheFiles())) {
            budget.check();
            java.security.MessageDigest digest;
            try {
                digest = java.security.MessageDigest.getInstance("MD5");
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            try (InputStream input = new FileInputStream(file);
                    OutputStream output =
                            new java.security.DigestOutputStream(
                                    OutputStream.nullOutputStream(), digest)) {
                budget.copy(input, output);
            }
            hashes.append(
                    String.format(
                            Locale.ROOT, "%032x", new java.math.BigInteger(1, digest.digest())));
        }
        budget.check();
        return Math.abs(hashes.toString().hashCode()) + "";
    }

    default void faviconHandle(String faviconIconBase64, String saveFilePath, Boolean saveToCache) {
        if (StringUtils.isEmpty(faviconIconBase64)) {
            copyResourceToCacheFolder(saveFilePath);
            return;
        }
        try {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            File file = PathUtil.getStaticFile(saveFilePath);
            file.getParentFile().mkdirs();
            byte[] binBytes;
            if (faviconIconBase64.contains(",")) {
                binBytes = Base64.getDecoder().decode(faviconIconBase64.split(",")[1]);
            } else {
                binBytes = Base64.getDecoder().decode(faviconIconBase64);
            }
            IOUtil.writeBytesToFile(binBytes, file);
            if (Objects.equals(saveToCache, true)) {
                saveToCacheFolder(new ByteArrayInputStream(binBytes), saveFilePath);
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            LOGGER.warning("Save favicon error " + e.getMessage());
        }
    }

    default void copyResourceToCacheFolder(String resourceName) {
        InputStream inputStream = CacheServiceImpl.class.getResourceAsStream(resourceName);
        if (Objects.isNull(inputStream)) {
            LOGGER.warning("Missing resource " + resourceName);
            return;
        }
        saveToCacheFolder(inputStream, resourceName);
    }

    PublicWebSiteInfo getSiteInfo();

    default boolean isStaticHtmlEnabled() {
        PublicWebSiteInfo site = getSiteInfo();
        return site != null && Boolean.TRUE.equals(site.getGenerator_html_status());
    }

    default boolean isDisabled() {
        PublicWebSiteInfo site = getSiteInfo();
        return site == null
                || isDisabled(Boolean.TRUE.equals(site.getGenerator_html_status()), site.getHost());
    }

    default String getSiteVersion() {
        StringBuilder sb = new StringBuilder();
        for (File file : new TreeSet<>(getCacheFiles())) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            sb.append(SecurityUtils.md5ByFile(file));
        }
        return Math.abs(sb.toString().hashCode()) + "";
    }

    /**
     * Version of the completed export. Generators may retain it instead of rereading every file.
     */
    default String deliveryVersion() {
        return getSiteVersion();
    }

    default String deliveryVersionWithinBudget(StaticGenerationBudget budget) throws IOException {
        return getSiteVersionWithinBudget(budget);
    }

    String getVersionFileName();

    String getDbCacheKey();

    default boolean isSynchronized(String scheme) {
        try {
            if (isDisabled()) {
                return true;
            }
            String versionFile =
                    (Objects.nonNull(scheme) ? scheme : "https")
                            + "://"
                            + getSiteInfo().getHost()
                            + getContextPath()
                            + "/"
                            + getVersionFileName();
            String remoteSiteVersion =
                    HttpUtil.getInstance()
                            .getSuccessTextByUrl(versionFile + "?_t=" + System.currentTimeMillis());
            return Objects.equals(deliveryVersion(), remoteSiteVersion);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            if (Constants.debugLoggerPrintAble()) {
                LOGGER.severe("isSynchronized error, " + LoggerUtil.recordStackTraceMsg(e));
            } else {
                LOGGER.warning("isSynchronized error " + e.getMessage());
            }
        }
        return false;
    }

    /** A scheduled caller must not enter an unbounded network wait. */
    default boolean isSynchronizedWithinBudget(String scheme, long remainingMillis)
            throws IOException, InterruptedException {
        if (isDisabled()) return true;
        if (remainingMillis < 1) return false;
        String url =
                (scheme == null ? "https" : scheme)
                        + "://"
                        + getSiteInfo().getHost()
                        + getContextPath()
                        + "/"
                        + getVersionFileName()
                        + "?_t="
                        + System.currentTimeMillis();
        var deadline =
                com.zrlog.util.ExecutionDeadline.afterMillis(remainingMillis).capMillis(10000);
        var budget = new StaticGenerationBudget(deadline, () -> {});
        String expected = deliveryVersionWithinBudget(budget);
        var request =
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                        .timeout(Duration.ofMillis(Math.min(remainingMillis, 10000)))
                        .GET()
                        .build();
        var response = HttpUtil.getInstance().sendRequest(request, deadline, 1024);
        return response.statusCode() == 200 && Objects.equals(expected, response.body());
    }

    default File loadCacheFile(HttpRequest request) {
        String lang = I18nUtil.getAcceptLocal(request);
        String cacheKey = request.getUri();
        if (Objects.equals(cacheKey, "/")) {
            cacheKey = "/index.html";
        }
        File file = getCacheFile(lang, cacheKey);
        if (file.exists()) {
            return file;
        }
        return getCacheFile(getDefaultLang(), cacheKey);
    }

    String getContextPath();

    String getDefaultLang();

    private File getCacheFile(String lang, String uri) {
        StringJoiner fileSj = new StringJoiner("/");
        fileSj.add(lang);
        fileSj.add(getContextPath());
        fileSj.add(uri);
        return PathUtil.getCacheFile(fileSj.toString());
    }

    default File getCacheFile(String uri) {
        return getCacheFile(getDefaultLang(), uri);
    }

    default void saveToCacheFolder(InputStream inputStream, String uri) {
        try (InputStream source = inputStream) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (!isStaticHtmlEnabled()) return;
            File file = getCacheFile(uri);
            if (!file.exists()) file.getParentFile().mkdirs();
            try (FileOutputStream outputStream = new FileOutputStream(file)) {
                source.transferTo(outputStream);
            }
            getCacheFiles().add(file);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    Map<String, HandleState> getHandleStatusPageMap();

    Lock getParseLock();

    private void doParseHtml(File file) throws IOException {
        Map<String, HandleState> pages = getHandleStatusPageMap();
        // Each worker owns its staged file. Only link registration crosses worker boundaries.
        if (pages instanceof ConcurrentMap) {
            StaticSiteHtmlLinks.parseInto(file, getSiteInfo().getHost(), pages);
            return;
        }
        Lock lock = getParseLock();
        lock.lock();
        try {
            StaticSiteHtmlLinks.parseInto(file, getSiteInfo().getHost(), pages);
        } finally {
            lock.unlock();
        }
    }

    default String notFindFile() {
        return getContextPath() + "/error/404.html";
    }

    private CompletableFuture<Void> doAsyncFetch(
            String key, StaticSiteRenderer renderer, Executor executor, StaticPageBatch batch) {
        getHandleStatusPageMap().put(key, HandleState.HANDING);
        return CompletableFuture.runAsync(
                () -> {
                    try {
                        batch.checkRunning();
                        StaticSiteRenderer.RenderedPage page =
                                renderer.render(key, getSiteInfo().getHost(), this, null, batch);
                        if (page.file == null || !page.file.isFile())
                            throw new IOException("Static page generation produced no file");
                        if (!page.uri.startsWith(Constants.ADMIN_URI_BASE_PATH + "/")
                                && !Objects.equals(key, notFindFile())) {
                            doParseHtml(page.file);
                        }
                        getHandleStatusPageMap().put(key, HandleState.HANDLED);
                    } catch (Exception failure) {
                        getHandleStatusPageMap().put(key, HandleState.RE_FETCH);
                        throw new IllegalStateException("Could not generate " + key, failure);
                    }
                },
                executor);
    }

    Executor getExecutorService();

    List<File> getCacheFiles();

    /** Only pages owned by this generator can be retired on its next successful run. */
    default Set<java.nio.file.Path> publishedPages() {
        return Set.of();
    }

    default void publishedPages(Set<java.nio.file.Path> pages) {}

    default void invalidatePublicPages() {}

    @FunctionalInterface
    interface Publication {
        String install() throws IOException;
    }

    /** Let the owning site coordinate the final file swap with withdrawal and request writes. */
    default String publishPages(
            Map<java.nio.file.Path, java.nio.file.Path> staged,
            StaticGenerationBudget budget,
            Publication publication)
            throws IOException {
        return publication.install();
    }

    private String publish(StaticPageBatch batch, StaticGenerationBudget budget)
            throws IOException {
        return publishPages(
                batch.stagedPages(),
                budget,
                () -> {
                    try {
                        batch.checkRunning();
                        batch.install(budget);
                        String version =
                                budget == null
                                        ? getSiteVersion()
                                        : getSiteVersionWithinBudget(budget);
                        if (budget != null) budget.check();
                        batch.checkRunning();
                        saveCacheVersion(version);
                        batch.commit();
                        return version;
                    } catch (IOException | RuntimeException failure) {
                        // Restore the old files before the owner releases the publication guard.
                        try {
                            batch.rollback();
                        } catch (IOException rollback) {
                            failure.addSuppressed(rollback);
                        }
                        throw failure;
                    }
                });
    }

    default void doFetch(StaticSiteRenderer renderer) {
        long start = System.currentTimeMillis();

        try (var batch = new StaticPageBatch(this)) {
            while (true) {
                batch.checkRunning();
                List<String> pending =
                        getHandleStatusPageMap().entrySet().stream()
                                .filter(
                                        e ->
                                                e.getValue() == HandleState.NEW
                                                        || e.getValue() == HandleState.RE_FETCH)
                                .map(Map.Entry::getKey)
                                .collect(java.util.stream.Collectors.toList());
                if (pending.isEmpty()) break;
                batch.await(
                        CompletableFuture.allOf(
                                pending.stream()
                                        .map(
                                                key ->
                                                        doAsyncFetch(
                                                                key,
                                                                renderer,
                                                                getExecutorService(),
                                                                batch))
                                        .toArray(CompletableFuture[]::new)));
            }
            if (getHandleStatusPageMap().values().stream()
                    .anyMatch(state -> state != HandleState.HANDLED))
                throw new IllegalStateException("Static page generation is incomplete");
            publishAndLog(batch, null, start);
        } catch (Exception e) {
            throw new IllegalStateException("Static page generation failed", e);
        }
    }

    /** Request-lifetime generation never submits page work to the legacy executor. */
    default void doFetchWithinBudget(StaticSiteRenderer renderer, StaticGenerationBudget budget)
            throws Exception {
        budget.check();
        long start = System.currentTimeMillis();
        try (var batch = new StaticPageBatch(this)) {
            while (true) {
                budget.check();
                String key =
                        getHandleStatusPageMap().entrySet().stream()
                                .filter(
                                        entry ->
                                                entry.getValue() == HandleState.NEW
                                                        || entry.getValue() == HandleState.RE_FETCH)
                                .map(Map.Entry::getKey)
                                .sorted()
                                .findFirst()
                                .orElse(null);
                if (key == null) break;
                getHandleStatusPageMap().put(key, HandleState.HANDING);
                try {
                    StaticSiteRenderer.RenderedPage page =
                            renderer.render(key, getSiteInfo().getHost(), this, budget, batch);
                    budget.check();
                    if (page.file == null || !page.file.isFile())
                        throw new IOException("Static page generation produced no file");
                    if (!page.uri.startsWith(Constants.ADMIN_URI_BASE_PATH + "/")
                            && !Objects.equals(key, notFindFile())) {
                        Lock parse = getParseLock();
                        if (!parse.tryLock(budget.remainingMillis(), TimeUnit.MILLISECONDS))
                            throw new IllegalStateException(
                                    "Static page parsing time budget exhausted");
                        try {
                            budget.check();
                            StaticSiteHtmlLinks.parseInto(
                                    page.file, getSiteInfo().getHost(), getHandleStatusPageMap());
                        } finally {
                            parse.unlock();
                        }
                    }
                    budget.check();
                    getHandleStatusPageMap().put(key, HandleState.HANDLED);
                } catch (Exception error) {
                    getHandleStatusPageMap().put(key, HandleState.RE_FETCH);
                    throw error;
                }
            }
            if (getHandleStatusPageMap().values().stream()
                    .anyMatch(state -> state != HandleState.HANDLED))
                throw new IllegalStateException("Static page generation is incomplete");
            publishAndLog(batch, budget, start);
        }
        budget.check();
    }

    private void publishAndLog(StaticPageBatch batch, StaticGenerationBudget budget, long start)
            throws IOException {
        long rendered = System.currentTimeMillis();
        String version = publish(batch, budget);
        long installed = batch.installedAt;
        long finished = System.currentTimeMillis();
        long elapsed = finished - start;
        boolean slow = elapsed > Duration.ofSeconds(10).toMillis();
        if (slow || Constants.debugLoggerPrintAble()) {
            LOGGER.log(
                    slow ? java.util.logging.Level.WARNING : java.util.logging.Level.INFO,
                    "Generator ["
                            + getDbCacheKey()
                            + "] ["
                            + version
                            + "] "
                            + (slow ? "slow " : "")
                            + "size "
                            + getHandleStatusPageMap().size()
                            + " finished in "
                            + elapsed
                            + "ms"
                            + " render="
                            + (rendered - start)
                            + "ms install="
                            + (installed - rendered)
                            + "ms version="
                            + (finished - installed)
                            + "ms");
        }
    }

    StaticSiteType getType();

    private void saveCacheVersion(String version) throws IOException {
        var target = getCacheFile(getVersionFileName()).toPath();
        java.nio.file.Files.createDirectories(target.getParent());
        var pending = java.nio.file.Files.createTempFile(target.getParent(), ".version-", ".tmp");
        try {
            java.nio.file.Files.writeString(pending, version);
            java.nio.file.Files.move(
                    pending,
                    target,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            java.nio.file.Files.deleteIfExists(pending);
        }
    }

    enum HandleState {
        NEW,
        HANDING,
        RE_FETCH,
        HANDLED
    }
}

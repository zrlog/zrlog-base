package com.zrlog.business.service;

import com.hibegin.common.util.EnvKit;
import com.hibegin.common.util.LoggerUtil;
import com.hibegin.common.util.StringUtils;
import com.hibegin.http.server.api.HttpRequest;
import com.zrlog.business.plugin.PluginCorePlugin;
import com.zrlog.business.plugin.StaticGenerationBudget;
import com.zrlog.business.plugin.StaticSitePlugin;
import com.zrlog.business.plugin.type.StaticSiteType;
import com.zrlog.common.CacheService;
import com.zrlog.common.Constants;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.common.vo.PublicWebSiteInfo;
import com.zrlog.data.repository.WebSiteRepository;
import com.zrlog.util.ExecutionDeadline;
import com.zrlog.util.ThreadUtils;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/** 应用内缓存刷新，协调程序缓存、插件缓存和静态发布 */
@Singleton
public class CacheRefreshService {
    private static final Logger LOGGER = LoggerUtil.getLogger(CacheRefreshService.class);
    private final CacheService cacheService;
    private final jakarta.inject.Provider<WebSiteRepository> websites;
    private final Supplier<PluginCorePlugin> pluginCore;
    private final Supplier<List<StaticSitePlugin>> staticSites;

    private final Map<StaticSiteType, StaticRefreshQueue> queues =
            Map.of(
                    StaticSiteType.BLOG, new StaticRefreshQueue(),
                    StaticSiteType.ADMIN, new StaticRefreshQueue());

    @Inject
    public CacheRefreshService(
            CacheService cacheService,
            Supplier<PluginCorePlugin> pluginCore,
            Supplier<List<StaticSitePlugin>> staticSites,
            jakarta.inject.Provider<WebSiteRepository> websites) {
        this.websites = Objects.requireNonNull(websites);
        this.cacheService = Objects.requireNonNull(cacheService);
        this.pluginCore = Objects.requireNonNull(pluginCore);
        this.staticSites = Objects.requireNonNull(staticSites);
    }

    private static int getSyncTimeout() {
        if (EnvKit.isFaaSMode()) {
            // 建议配置 FaaS 为最大超时
            return 12 * 60;
        }
        return 3600;
    }

    public boolean isStaticSiteDisabled() {
        PublicWebSiteInfo site = cacheService.getPublicWebSiteInfo();
        return site == null
                || !Boolean.TRUE.equals(site.getGenerator_html_status())
                || StringUtils.isEmpty(site.getHost());
    }

    public void invalidatePublicPages() {
        cacheService.invalidatePublicArticles();
        for (StaticSitePlugin site : staticSites.get()) {
            if (site.getType() == StaticSiteType.BLOG) site.invalidatePublicPages();
        }
    }

    public void updateCache(
            boolean async, HttpRequest request, List<StaticSiteType> staticSiteTypeList) {
        try {
            if (async) {
                updateCacheAsync(request, staticSiteTypeList)
                        .whenComplete(
                                (generated, error) -> {
                                    if (error != null)
                                        LOGGER.log(Level.SEVERE, "Refresh cache error", error);
                                });
            } else {
                updateCacheSynchronouslyOrThrow(request, staticSiteTypeList);
            }
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Refresh cache error ", e);
        }
    }

    /** Refresh public data now, then report whether any static pages were generated. */
    public CompletableFuture<Boolean> updateCacheAsync(
            HttpRequest request, List<StaticSiteType> types) {
        try {
            long start = System.currentTimeMillis();
            BaseDataInitVO data = cacheService.refreshInitData();
            if (types != null && types.size() == 1 && !isStaticSiteDisabled()) {
                return enqueue(request, types.get(0), data.getVersion(), start);
            }
            // No site, or a combined blog + admin update: prepare the common plugin data once.
            return CompletableFuture.supplyAsync(
                    () -> {
                        notifyPluginUpdateCache(String.valueOf(data.getVersion()), request);
                        return !isStaticSiteDisabled() && refreshStaticSiteCache(request, types);
                    },
                    ThreadUtils::start);
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    /** Refresh public data immediately and wait for the run covering this change. */
    public void updateCacheSynchronouslyOrThrow(HttpRequest request, List<StaticSiteType> types) {
        long start = System.currentTimeMillis();
        BaseDataInitVO data = cacheService.refreshInitData();
        if (types != null && types.size() == 1 && !isStaticSiteDisabled()) {
            await(enqueue(request, types.get(0), data.getVersion(), start));
        } else {
            notifyPluginUpdateCache(String.valueOf(data.getVersion()), request);
            if (!isStaticSiteDisabled()) refreshStaticSiteCache(request, types);
        }
    }

    /**
     * Scheduled work stays in its invoking request. The fence is checked between effects and waits;
     * unlike the interactive refresh this entry does not create detached executor tasks or retry
     * forever.
     */
    public void updateCacheWithinBudget(
            HttpRequest request,
            List<StaticSiteType> types,
            String executionId,
            int actorId,
            java.util.function.LongSupplier remainingMillis,
            Runnable fence)
            throws Exception {
        if (executionId == null || !executionId.matches("[a-zA-Z0-9_.-]{1,128}") || actorId < 1)
            throw new IllegalArgumentException("Invalid cache refresh identity");
        StaticGenerationBudget budget =
                new StaticGenerationBudget(
                        ExecutionDeadline.afterMillis(Math.max(0, remainingMillis.getAsLong())),
                        fence,
                        executionId,
                        actorId);
        budget.check();
        BaseDataInitVO data = cacheService.refreshInitData();
        PluginCorePlugin plugins = pluginCore.get();
        if (plugins != null) {
            budget.check();
            if (!plugins.isStarted() && !plugins.startWithinBudget(budget.remainingMillis()))
                throw new IllegalStateException("Plugin core is unavailable");
            budget.check();
            if (!plugins.refreshCacheWithinBudget(
                    data.getVersion() + "", executionId, actorId, budget.remainingMillis())) {
                throw new IllegalStateException("Plugin cache refresh failed");
            }
        }
        budget.check();
        if (isStaticSiteDisabled()) return;
        for (StaticSitePlugin site : staticSites.get()) {
            if (!types.contains(site.getType())) continue;
            queues.get(site.getType())
                    .withinBudget(
                            budget,
                            () -> {
                                deliverWithinBudget(site, plugins, request, budget);
                                return null;
                            });
        }
        budget.check();
    }

    private void deliverWithinBudget(
            StaticSitePlugin site,
            PluginCorePlugin plugins,
            HttpRequest request,
            StaticGenerationBudget budget)
            throws Exception {
        budget.check();
        if (!site.startWithinBudget(budget))
            throw new IllegalStateException("Static page generation failed");
        budget.check();
        String version = site.deliveryVersionWithinBudget(budget);
        if (plugins != null
                && !plugins.refreshCacheWithinBudget(
                        version,
                        budget.executionId(),
                        budget.actorId(),
                        budget.remainingMillis())) {
            throw new IllegalStateException("Static page delivery failed");
        }
        while (true) {
            budget.check();
            long remaining = budget.remainingMillis();
            if (site.isSynchronizedWithinBudget(request.getScheme(), remaining)) {
                budget.check();
                websites.get().updateByKV(site.getDbCacheKey(), version);
                break;
            }
            Thread.sleep(Math.min(250, remaining));
        }
    }

    private boolean notifyPluginUpdateCache(String cacheVersion, HttpRequest request) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        PluginCorePlugin plugins = pluginCore.get();
        if (plugins == null) return true;
        if (!plugins.isStarted() && !plugins.start()) return false;
        return plugins.refreshCache(cacheVersion, request);
    }

    private void waitStaticSiteCacheSync(
            HttpRequest request, StaticSitePlugin staticSitePlugin, String version)
            throws InterruptedException {
        for (; ; ) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (staticSitePlugin.isSynchronized(request.getScheme())) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (!version.equals(staticSitePlugin.deliveryVersion()))
                    throw new IllegalStateException("Static site version changed during delivery");
                try {
                    websites.get().updateByKV(staticSitePlugin.getDbCacheKey(), version);
                } catch (SQLException e) {
                    LOGGER.log(Level.SEVERE, "update site version " + version + " cache error", e);
                }
                if (Constants.debugLoggerPrintAble()) {
                    LOGGER.info("update site version " + version + " cache success");
                }
                return;
            }
            Thread.sleep(1000);
        }
    }

    public boolean refreshStaticSiteCache(HttpRequest request, List<StaticSiteType> siteTypes) {
        if (siteTypes == null || siteTypes.isEmpty()) {
            return false;
        }
        List<CompletableFuture<Boolean>> tasks =
                siteTypes.stream()
                        .distinct()
                        .map(type -> enqueue(request, type, null, System.currentTimeMillis()))
                        .collect(Collectors.toList());
        try {
            await(CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0])));
            return tasks.stream().anyMatch(CompletableFuture::join);
        } finally {
            tasks.forEach(task -> task.cancel(true));
        }
    }

    private CompletableFuture<Boolean> enqueue(
            HttpRequest request, StaticSiteType type, Long version, long start) {
        long queued = System.currentTimeMillis();
        return queues.get(type)
                .submit(
                        version,
                        () -> generateAndSync(request, type, version, start, queued),
                        TimeUnit.SECONDS.toMillis(getSyncTimeout()));
    }

    private boolean generateAndSync(
            HttpRequest request, StaticSiteType type, Long dataVersion, long start, long queued)
            throws InterruptedException {
        long acquired = System.currentTimeMillis();
        if (dataVersion != null) {
            if (!notifyPluginUpdateCache(String.valueOf(dataVersion), request))
                throw new IllegalStateException("Plugin cache refresh failed");
            if (isStaticSiteDisabled()) return false;
        }
        boolean generated = false;
        for (StaticSitePlugin site : staticSites.get()) {
            if (site.getType() != type) continue;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            long prepared = System.currentTimeMillis();
            if (!site.start()) throw new IllegalStateException("Static generation rejected");
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            long rendered = System.currentTimeMillis();
            String version = site.deliveryVersion();
            if (!notifyPluginUpdateCache(version, request))
                throw new IllegalStateException("Static page delivery failed");
            long notified = System.currentTimeMillis();
            waitStaticSiteCacheSync(request, site, version);
            long finished = System.currentTimeMillis();
            boolean slow = finished - start > 10000;
            if (slow || Constants.debugLoggerPrintAble()) {
                LOGGER.log(
                        slow ? Level.WARNING : Level.INFO,
                        "Static delivery ["
                                + type
                                + "] ["
                                + version
                                + "]"
                                + " data="
                                + (queued - start)
                                + "ms queue="
                                + (acquired - queued)
                                + "ms prepare="
                                + (prepared - acquired)
                                + "ms generate="
                                + (rendered - prepared)
                                + "ms notify="
                                + (notified - rendered)
                                + "ms sync="
                                + (finished - notified)
                                + "ms");
            }
            generated = true;
        }
        return generated;
    }

    private static void await(CompletableFuture<?> task) {
        try {
            task.get();
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new RuntimeException(interrupted);
        } catch (ExecutionException failure) {
            throw new RuntimeException(failure);
        }
    }
}

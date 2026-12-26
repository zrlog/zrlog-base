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
        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        try {
            BaseDataInitVO data = cacheService.refreshInitData();
            ThreadUtils.start(
                    () -> {
                        try {
                            completion.complete(
                                    refreshPluginCacheData(data.getVersion() + "", request, types));
                        } catch (Throwable error) {
                            completion.completeExceptionally(error);
                            if (error instanceof Error) throw (Error) error;
                        }
                    });
        } catch (RuntimeException error) {
            completion.completeExceptionally(error);
        }
        return completion;
    }

    /**
     * Refreshes cache data synchronously for callers that need to report the actual completion
     * result.
     */
    public void updateCacheSynchronouslyOrThrow(
            HttpRequest request, List<StaticSiteType> staticSiteTypeList) {
        BaseDataInitVO initVO = cacheService.refreshInitData();
        refreshPluginCacheData(initVO.getVersion() + "", request, staticSiteTypeList);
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
            budget.check();
            if (!site.startWithinBudget(budget))
                throw new IllegalStateException("Static page generation failed");
            budget.check();
            String version = site.getSiteVersionWithinBudget(budget);
            if (plugins != null
                    && !plugins.refreshCacheWithinBudget(
                            version, executionId, actorId, budget.remainingMillis())) {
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
        budget.check();
    }

    private void notifyPluginUpdateCache(String cacheVersion, HttpRequest request) {
        // 启动插件
        PluginCorePlugin pluginCorePlugin = pluginCore.get();
        if (Objects.nonNull(pluginCorePlugin) && !pluginCorePlugin.isStarted()) {
            pluginCorePlugin.start();
        }
        // plugin cache
        if (Objects.nonNull(pluginCorePlugin)) {
            pluginCorePlugin.refreshCache(cacheVersion, request);
        }
    }

    private void waitStaticSiteCacheSync(HttpRequest request, StaticSitePlugin staticSitePlugin) {
        // 启动插件
        String version = staticSitePlugin.getSiteVersion();
        notifyPluginUpdateCache(version, request);
        for (; ; ) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (staticSitePlugin.isSynchronized(request.getScheme())) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (!version.equals(staticSitePlugin.getSiteVersion()))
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
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
    }

    public boolean refreshStaticSiteCache(HttpRequest request, List<StaticSiteType> siteTypes) {
        if (siteTypes == null || siteTypes.isEmpty()) {
            return false;
        }
        List<StaticSitePlugin> staticSitePlugins =
                staticSites.get().stream()
                        .filter(e -> siteTypes.contains(e.getType()))
                        .collect(Collectors.toList());
        if (staticSitePlugins.isEmpty()) {
            return false;
        }
        ExecutorService executorService = ThreadUtils.newFixedThreadPool(staticSitePlugins.size());
        try {
            CompletableFuture.allOf(
                            staticSitePlugins.stream()
                                    .map(
                                            staticSitePlugin -> {
                                                return CompletableFuture.runAsync(
                                                        () -> {
                                                            if (!staticSitePlugin.start())
                                                                throw new IllegalStateException(
                                                                        "Static generation rejected");
                                                            if (Thread.currentThread()
                                                                    .isInterrupted())
                                                                throw new CancellationException();
                                                            notifyPluginUpdateCache(
                                                                    staticSitePlugin
                                                                            .getSiteVersion(),
                                                                    request);
                                                            waitStaticSiteCacheSync(
                                                                    request, staticSitePlugin);
                                                        },
                                                        executorService);
                                            })
                                    .toArray(CompletableFuture[]::new))
                    .get(getSyncTimeout(), TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new RuntimeException(e);
        } finally {
            executorService.shutdownNow();
        }
    }

    private boolean refreshPluginCacheData(
            String cacheVersion, HttpRequest request, List<StaticSiteType> staticSiteTypeList) {
        notifyPluginUpdateCache(cacheVersion, request);
        return !isStaticSiteDisabled() && refreshStaticSiteCache(request, staticSiteTypeList);
    }
}

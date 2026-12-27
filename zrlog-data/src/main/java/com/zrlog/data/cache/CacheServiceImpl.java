package com.zrlog.data.cache;

import static com.zrlog.data.cache.StartupData.CACHE_KEY;

import com.hibegin.common.util.LoggerUtil;
import com.hibegin.common.util.ObjectUtil;
import com.hibegin.common.util.StringUtils;
import com.zrlog.common.CacheService;
import com.zrlog.common.Constants;
import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.dto.TypeDTO;
import com.zrlog.common.cache.dto.UserBasicDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.common.vo.PublicWebSiteInfo;
import com.zrlog.data.exception.DAOException;
import com.zrlog.data.repository.TagRepository;
import com.zrlog.data.repository.TypeRepository;
import com.zrlog.data.repository.UserRepository;
import com.zrlog.data.repository.WebSiteRepository;
import com.zrlog.data.service.BaseDataDbService;
import com.zrlog.data.service.DistributedLock;
import com.zrlog.data.util.WebSiteUtils;
import com.zrlog.util.ThreadUtils;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/** 对缓存数据的操作 */
public class CacheServiceImpl implements CacheService {
    private static final Logger LOGGER = LoggerUtil.getLogger(CacheServiceImpl.class);

    private static final long VISIBILITY_INTERVAL = TimeUnit.MINUTES.toNanos(5);
    private final AtomicLong version;
    // Only snapshots loaded by this process cover local writes.
    private volatile long loadedVersion;
    // Guarded by this. Ordinary refreshes can share a read, withdrawals must fence it out.
    private long invalidatedVersion;
    private final BooleanSupplier installed;
    private final DistributedLock lock;
    private final jakarta.inject.Provider<WebSiteRepository> websites;
    private final jakarta.inject.Provider<TypeRepository> types;
    private final jakarta.inject.Provider<TagRepository> tags;
    private final jakarta.inject.Provider<UserRepository> users;
    private final BaseDataDbService baseData;
    private final WebsiteCacheService websiteCache;
    private volatile BaseDataInitVO cacheInit;
    private volatile String cachedVisibility = "";
    // The shared maintenance job may run on another host. One visitor per interval
    // checks on behalf of this process; other visitors keep using the local snapshot.
    private final AtomicLong nextVisibilityCheck =
            new AtomicLong(System.nanoTime() + VISIBILITY_INTERVAL);

    @Inject
    public CacheServiceImpl(
            BooleanSupplier installed,
            jakarta.inject.Provider<WebSiteRepository> websites,
            jakarta.inject.Provider<TypeRepository> types,
            jakarta.inject.Provider<TagRepository> tags,
            jakarta.inject.Provider<UserRepository> users,
            BaseDataDbService baseData,
            WebsiteCacheService websiteCache,
            DistributedLock.Factory locks,
            StartupData startupData) {
        this.websites = Objects.requireNonNull(websites);
        this.types = Objects.requireNonNull(types);
        this.tags = Objects.requireNonNull(tags);
        this.users = Objects.requireNonNull(users);
        this.baseData = Objects.requireNonNull(baseData);
        this.websiteCache = Objects.requireNonNull(websiteCache);
        this.lock = locks.create("base-data-init-cache");
        this.installed = Objects.requireNonNull(installed, "installed");
        long versionStart =
                Long.parseLong(new SimpleDateFormat("yyyyMMddHHmmss").format(new Date()) + "00000");
        this.version = new AtomicLong(versionStart);
        StartupData.Snapshot startup;
        try {
            startup = startupData.takeCache();
        } catch (SQLException e) {
            throw new DAOException(e);
        }
        if (startup.visibility == null) {
            BaseDataInitVO previous =
                    websiteCache.decodeJson(CACHE_KEY, startup.cache, BaseDataInitVO.class);
            cachedVisibility = null;
            cacheInit = previous != null ? previous.withoutArticles() : loadWithoutArticles();
        } else {
            this.cacheInit = websiteCache.decodeInitData(startup);
            if (cacheInit != null) cachedVisibility = startup.visibility;
            else if (StringUtils.isEmpty(startup.cache) || !startup.visibility.isEmpty())
                this.cacheInit = getInitData();
        }
    }

    private BaseDataInitVO loadWithoutArticles() {
        ExecutorService executor = ThreadUtils.newFixedThreadPool(10);
        try {
            BaseDataInitVO site = baseData.queryCacheInit(executor).withoutArticles();
            site.setVersion(version.incrementAndGet());
            return site;
        } finally {
            executor.shutdown();
        }
    }

    @Override
    public long getWebSiteVersion() {
        if (Objects.isNull(cacheInit)) {
            return 0;
        }
        return ObjectUtil.requireNonNullElse(cacheInit.getWebSiteVersion(), 0L);
    }

    private long getUpdateVersion(boolean cleanAble) {
        if (Objects.isNull(cacheInit) || cleanAble) {
            return version.incrementAndGet();
        }
        return version.get();
    }

    @Override
    public BaseDataInitVO getInitData() {
        if (cacheInit != null) cachedPublicVisibility();
        return getInitData(false);
    }

    @Override
    public BaseDataInitVO refreshInitData() {
        return getInitData(true);
    }

    private String readVisibility() {
        try {
            return ArticleVisibility.read(websites.get());
        } catch (SQLException e) {
            throw new DAOException(e);
        }
    }

    @Override
    public String cachedPublicVisibility() {
        return cachedPublicVisibility(System.nanoTime());
    }

    String cachedPublicVisibility(long now) {
        long next = nextVisibilityCheck.get();
        if (now - next >= 0 && nextVisibilityCheck.compareAndSet(next, now + VISIBILITY_INTERVAL)) {
            try {
                ensurePublicVisibility();
            } catch (RuntimeException unavailable) {
                LOGGER.warning("Public cache check deferred: " + unavailable.getMessage());
            }
        }
        return cachedVisibility;
    }

    @Override
    public synchronized void invalidatePublicArticles() {
        invalidatedVersion = version.incrementAndGet();
        discardArticles();
    }

    private void discardArticles() {
        loadedVersion = 0;
        cachedVisibility = null;
        if (cacheInit != null) cacheInit = cacheInit.withoutArticles();
    }

    @Override
    public String ensurePublicVisibility() {
        if (!installed.getAsBoolean()) return "";
        String current = readVisibility();
        if (!current.equals(cachedVisibility)) {
            invalidatePublicArticles();
            refreshInitData();
            current = readVisibility();
            if (!current.equals(cachedVisibility)) {
                invalidatePublicArticles();
                throw new IllegalStateException("Article visibility changed during refresh");
            }
        }
        return current;
    }

    // Called while holding this monitor, together with the snapshot update it protects.
    private void checkVisibility(long loadingVersion) {
        if (loadingVersion < invalidatedVersion)
            throw new IllegalStateException("Article visibility changed during refresh");
    }

    private BaseDataInitVO getInitData(boolean cleanAble) {
        long expectVersion = getUpdateVersion(cleanAble);
        if (!cleanAble && Objects.nonNull(cacheInit)) {
            return cacheInit;
        }
        try {
            if (!lock.tryLock(2, TimeUnit.MINUTES, () -> loadedVersion >= expectVersion)) {
                if (loadedVersion >= expectVersion) return cacheInit;
                throw new IllegalStateException("Timed out waiting for the data refresh lock");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DAOException(e);
        }
        try {
            // The first lock holder reads for all writes already requested. Skip only when
            // another reader actually loaded this version, never just because one is waiting.
            if (loadedVersion >= expectVersion) return cacheInit;
            long loadingVersion = version.get();
            long start = System.currentTimeMillis();
            ExecutorService executor = ThreadUtils.newFixedThreadPool(10);
            try {
                String visibility = readVisibility();
                synchronized (this) {
                    checkVisibility(loadingVersion);
                    if (!visibility.equals(cachedVisibility)) discardArticles();
                }
                BaseDataInitVO refreshed = baseData.queryCacheInit(executor);
                refreshed.setVersion(loadingVersion);
                synchronized (this) {
                    checkVisibility(loadingVersion);
                    cacheInit = refreshed;
                    cachedVisibility = visibility;
                    nextVisibilityCheck.set(System.nanoTime() + VISIBILITY_INTERVAL);
                }
                if (!websiteCache.putInitData(refreshed, visibility)) {
                    LOGGER.severe("Save base data cache failed");
                }
                synchronized (this) {
                    checkVisibility(loadingVersion);
                    loadedVersion = loadingVersion;
                }
            } finally {
                executor.shutdown();
                if (Constants.debugLoggerPrintAble()) {
                    LOGGER.info(
                            "RefreshInitDataCache ["
                                    + version
                                    + "] used time "
                                    + (System.currentTimeMillis() - start)
                                    + "ms");
                }
            }
        } finally {
            lock.unlock();
        }
        return cacheInit;
    }

    @Override
    public List<TypeDTO> getArticleTypes() {
        if (Objects.nonNull(cacheInit)) {
            return cacheInit.getTypes();
        }
        try {
            return types.get().findAll();
        } catch (SQLException e) {
            throw new DAOException(e);
        }
    }

    @Override
    public List<TagDTO> getTags() {
        if (Objects.nonNull(cacheInit)) {
            return cacheInit.getTags();
        }
        try {
            return tags.get().findAll();
        } catch (SQLException e) {
            throw new DAOException(e);
        }
    }

    @Override
    public UserBasicDTO getUserInfoById(Long userId) {
        if (Objects.nonNull(cacheInit)) {
            UserBasicDTO userBasicDTO =
                    cacheInit.getUsers().stream()
                            .filter(e -> Objects.equals(e.getUserId(), userId))
                            .findFirst()
                            .orElse(null);
            if (Objects.nonNull(userBasicDTO)) {
                return userBasicDTO;
            }
        }
        try {
            return users.get().findBasicById(userId);
        } catch (SQLException e) {
            throw new DAOException(e);
        }
    }

    @Override
    public Map<String, Object> getTemplateConfigMapWithCache(String template) {
        if (Objects.nonNull(cacheInit)) {
            Map<String, Map<String, Object>> templateConfigCacheMap =
                    cacheInit.getTemplateConfigCacheMap();
            if (Objects.nonNull(templateConfigCacheMap)) {
                Map<String, Object> configMap = templateConfigCacheMap.get(template);
                if (Objects.nonNull(configMap)) {
                    return configMap;
                }
            }
        }
        return websites.get().getTemplateConfigMap(template);
    }

    @Override
    public PublicWebSiteInfo getPublicWebSiteInfo() {
        if (!installed.getAsBoolean()) {
            PublicWebSiteInfo publicWebSiteInfo =
                    WebSiteUtils.fillDefaultInfo(new PublicWebSiteInfo());
            // blog
            publicWebSiteInfo.setAppId("");
            publicWebSiteInfo.setTitle("");
            publicWebSiteInfo.setSecond_title("");
            publicWebSiteInfo.setKeywords("");
            publicWebSiteInfo.setDescription("");
            publicWebSiteInfo.setStaticResourceHost("");

            // other
            publicWebSiteInfo.setWebCm("");
            publicWebSiteInfo.setIcp("");
            publicWebSiteInfo.setRobotRuleContent("");
            // plugin
            publicWebSiteInfo.setComment_plugin_name("");
            publicWebSiteInfo.setHost("");
            publicWebSiteInfo.setSystem_notification("");
            publicWebSiteInfo.setAuthor("");
            return publicWebSiteInfo;
        }
        if (Objects.nonNull(cacheInit)) {
            PublicWebSiteInfo db = cacheInit.getWebSite();
            if (Objects.nonNull(db)) {
                return db;
            }
        }
        return websites.get().getPublicWebSite();
    }
}

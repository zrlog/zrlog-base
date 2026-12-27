package com.zrlog.data.cache;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;
import com.hibegin.common.dao.DataSourceWrapper;
import com.zrlog.common.TokenService;
import com.zrlog.common.ZrLogConfig;
import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.dto.TypeDTO;
import com.zrlog.common.cache.dto.UserBasicDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.common.vo.PublicWebSiteInfo;
import com.zrlog.data.di.DaggerDataComponent;
import com.zrlog.data.repository.TagRepository;
import com.zrlog.data.repository.TypeRepository;
import com.zrlog.data.repository.UserRepository;
import com.zrlog.data.repository.WebSiteRepository;
import com.zrlog.data.service.BaseDataDbService;
import com.zrlog.data.service.DistributedLock;
import com.zrlog.model.Tag;
import com.zrlog.model.Type;
import com.zrlog.model.User;
import com.zrlog.plugin.IPlugin;
import com.zrlog.plugin.Plugins;
import com.zrlog.test.support.ZrLogTestDatabase;
import com.zrlog.test.support.ZrLogTestDatabase.DatabaseType;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import sun.misc.Unsafe;

@RunWith(Parameterized.class)
public class CacheServiceImplDatabaseTest {

    private final DatabaseType databaseType;
    private com.zrlog.common.ZrLogConfig applicationConfig;

    public CacheServiceImplDatabaseTest(DatabaseType databaseType) {
        this.databaseType = databaseType;
    }

    @Parameterized.Parameters(name = "{0}")
    public static DatabaseType[] databases() {
        return DatabaseType.values();
    }

    private static BaseDataInitVO cachedInit() {
        BaseDataInitVO init = new BaseDataInitVO();
        init.setVersion(123L);
        init.setWebSiteVersion(99L);
        PublicWebSiteInfo webSite = new PublicWebSiteInfo();
        webSite.setTitle("Cached Site");
        init.setWebSite(webSite);
        TypeDTO type = new TypeDTO();
        type.setId(7L);
        type.setAlias("cached");
        type.setTypeName("Cached Type");
        TagDTO tag = new TagDTO();
        tag.setId(7L);
        tag.setText("cached");
        tag.setCount(1L);
        UserBasicDTO user = new UserBasicDTO();
        user.setUserId(7L);
        user.setUserName("cached-user");
        init.setTypes(List.of(type));
        init.setTags(List.of(tag));
        init.setUsers(List.of(user));
        init.setTemplateConfigCacheMap(Map.of("default", Map.of("color", "red")));
        return init;
    }

    private static void seedLookupTables(ZrLogTestDatabase db) throws Exception {
        User user = new User();
        user.setEmail("db@example.com");
        user.setPassword("password");
        user.setUserName("db-user");
        user.setHeader("/avatar.png");
        new UserRepository(db.dataSource()).insert(user);
        Type type = new Type();
        type.setAlias("db");
        type.setTypeName("Db Type");
        type.setRemark("Db posts");
        new TypeRepository(db.dataSource()).insert(type);
        Tag tag = new Tag();
        tag.setText("db-tag");
        tag.setCount(2);
        new TagRepository(db.dataSource()).insert(tag);
    }

    private static ZrLogConfig testConfig(boolean installed) throws Exception {
        TestZrLogConfig config = allocate(TestZrLogConfig.class);
        Field installedField = TestZrLogConfig.class.getDeclaredField("installed");
        installedField.setAccessible(true);
        installedField.set(config, installed);
        return config;
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (T) ((Unsafe) field.get(null)).allocateInstance(type);
    }

    @Test
    public void withdrawalDuringReadRejectsTheSnapshotAndAllowsTheNextRefresh() throws Exception {
        try (var db = ZrLogTestDatabase.open(databaseType)) {
            var component = DaggerDataComponent.factory().create(db::dataSource, () -> true);
            String original = new Gson().toJson(cachedInit());
            component
                    .website()
                    .insert(WebSiteRepository.entry(StartupData.CACHE_KEY, original, ""));
            var reader =
                    new BaseDataDbService(
                            component::link,
                            component::log,
                            component::navigation,
                            component::plugin,
                            component::tag,
                            component::type,
                            component::user,
                            component::website) {
                        Runnable afterRead = () -> {};

                        @Override
                        public BaseDataInitVO queryCacheInit(Executor executor) {
                            var snapshot = super.queryCacheInit(executor);
                            afterRead.run();
                            return snapshot;
                        }
                    };
            var service =
                    new CacheServiceImpl(
                            () -> true,
                            component::website,
                            component::type,
                            component::tag,
                            component::user,
                            reader,
                            component.websiteCache(),
                            component.locks(),
                            component.startupData());
            reader.afterRead = service::invalidatePublicArticles;
            assertThrows(IllegalStateException.class, service::refreshInitData);
            assertNull(service.cachedPublicVisibility());
            assertEquals(Long.valueOf(123L), service.getInitData().getVersion());
            assertEquals(original, component.website().findValueByName(StartupData.CACHE_KEY));

            reader.afterRead = () -> {};
            component.website().updateByKV("article_visibility", "withdrawn");
            assertTrue(service.refreshInitData().getVersion() > 123L);
            assertEquals("withdrawn", service.cachedPublicVisibility());
        }
    }

    @Test
    public void concurrentRefreshesSkipIntermediateQueriesWithoutReturningTheOldSnapshot()
            throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            var component = DaggerDataComponent.factory().create(db::dataSource, () -> true);
            component
                    .website()
                    .insert(
                            WebSiteRepository.entry(
                                    StartupData.CACHE_KEY, new Gson().toJson(cachedInit()), ""));
            var arrivals = new CountDownLatch(2);
            var lock =
                    new DistributedLock(component::website, "cache-test") {
                        @Override
                        public boolean tryLock(
                                long timeout,
                                TimeUnit unit,
                                java.util.function.BooleanSupplier cancelled)
                                throws InterruptedException {
                            arrivals.countDown();
                            assertTrue(arrivals.await(5, TimeUnit.SECONDS));
                            return super.tryLock(timeout, unit, cancelled);
                        }
                    };
            var service =
                    new CacheServiceImpl(
                            () -> true,
                            component::website,
                            component::type,
                            component::tag,
                            component::user,
                            component.baseData(),
                            component.websiteCache(),
                            key -> lock,
                            component.startupData());
            assertEquals(Long.valueOf(123L), service.getInitData().getVersion());
            var workers = Executors.newFixedThreadPool(2);
            try {
                var first = workers.submit(service::refreshInitData);
                var second = workers.submit(service::refreshInitData);
                var latest = first.get(10, TimeUnit.SECONDS);
                assertTrue(latest.getVersion() > 123L);
                assertSame(latest, second.get(10, TimeUnit.SECONDS));
                assertSame(latest, service.getInitData());
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Test
    public void malformedMarkerWithoutStoredDataStillLoadsDynamicSiteSettings() throws Exception {
        try (var db = ZrLogTestDatabase.open(databaseType)) {
            var websites = new WebSiteRepository(db.dataSource());
            websites.updateByKV("title", "Readable");
            websites.updateByKV("article_visibility", "");
            var cache = DaggerDataComponent.factory().create(db::dataSource, () -> true).cache();
            assertNull(cache.cachedPublicVisibility());
            assertEquals("Readable", cache.getInitData().getWebSite().getTitle());
            assertTrue(cache.getInitData().getHotLogs().isEmpty());
            websites.updateByKV("article_visibility", "restored");
            cache.refreshInitData();
            assertEquals("restored", cache.cachedPublicVisibility());
        }
    }

    @Test
    public void visitorsReuseLocalDataAndMissedMaintenanceIsRecoveredOnExpiry() throws Exception {
        try (var db = ZrLogTestDatabase.open(databaseType)) {
            var websites = new WebSiteRepository(db.dataSource());
            websites.updateByKV("title", "Public site");
            var cache =
                    (CacheServiceImpl)
                            DaggerDataComponent.factory()
                                    .create(db::dataSource, () -> true)
                                    .cache();
            var original = cache.getInitData();
            websites.updateByKV("article_visibility", "other-instance");
            for (int i = 0; i < 10; i++) {
                assertEquals("", cache.cachedPublicVisibility());
                assertSame(original, cache.getInitData());
            }
            // Only the first expired reader checks the shared marker.
            long expiry = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
            assertEquals("other-instance", cache.cachedPublicVisibility(expiry));
            assertTrue(cache.getInitData().getVersion() > original.getVersion());
            websites.updateByKV("article_visibility", "scheduled");
            cache.refreshInitData();
            assertEquals("scheduled", cache.cachedPublicVisibility());

            db.execute("UPDATE website SET value='' WHERE name='article_visibility'");
            var snapshot = cache.getInitData();
            assertEquals("scheduled", cache.cachedPublicVisibility(expiry));
            assertSame(snapshot, cache.getInitData());
            cache.invalidatePublicArticles();
            assertNull(cache.cachedPublicVisibility(expiry + TimeUnit.MINUTES.toNanos(6)));
            assertEquals("Public site", cache.getInitData().getWebSite().getTitle());
            websites.updateByKV("article_visibility", "recovered");
            assertEquals("recovered", cache.ensurePublicVisibility());
        }
    }

    @Test
    public void shouldLoadExistingInitCacheFromWebsiteTable() throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            applicationConfig = testConfig(true);
            BaseDataInitVO cached = cachedInit();
            WebSiteRepository websites = new WebSiteRepository(db.dataSource());
            websites.insert(
                    WebSiteRepository.entry(
                            "cache_v1:base_data_init_v3", new Gson().toJson(cached), ""));
            websites.insert(WebSiteRepository.entry("zrlogSqlVersion", "7", ""));

            CacheServiceImpl service =
                    ((CacheServiceImpl)
                            DaggerDataComponent.factory()
                                    .create(() -> db.dataSource(), applicationConfig::isInstalled)
                                    .cache());

            assertEquals(99L, service.getWebSiteVersion());
            assertEquals("Cached Type", service.getArticleTypes().get(0).getTypeName());
            assertEquals("cached", service.getTags().get(0).getText());
            assertEquals("cached-user", service.getUserInfoById(7L).getUserName());
            assertEquals("red", service.getTemplateConfigMapWithCache("default").get("color"));
            assertEquals("Cached Site", service.getPublicWebSiteInfo().getTitle());
            assertEquals(cached.getVersion(), service.getInitData().getVersion());
        }
    }

    @Test
    public void shouldFallbackToDatabaseWhenStoredInitCacheIsInvalid() throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            applicationConfig = testConfig(false);
            seedLookupTables(db);
            WebSiteRepository websites = new WebSiteRepository(db.dataSource());
            websites.insert(WebSiteRepository.entry("cache_v1:base_data_init_v3", "{bad-json", ""));
            websites.insert(WebSiteRepository.entry("default_setting", "{\"color\":\"blue\"}", ""));

            CacheServiceImpl service =
                    ((CacheServiceImpl)
                            DaggerDataComponent.factory()
                                    .create(() -> db.dataSource(), applicationConfig::isInstalled)
                                    .cache());

            assertEquals(0L, service.getWebSiteVersion());
            assertEquals("Db Type", service.getArticleTypes().get(0).getTypeName());
            assertEquals("db-tag", service.getTags().get(0).getText());
            assertEquals("db-user", service.getUserInfoById(1L).getUserName());
            assertEquals("blue", service.getTemplateConfigMapWithCache("default").get("color"));
            assertEquals("", service.getPublicWebSiteInfo().getTitle());
            assertFalse(service.getPublicWebSiteInfo().getDisable_comment_status());
        }
    }

    @Test
    public void shouldReadPublicWebsiteInfoFromDatabaseWhenInstalledAndCacheIsMissing()
            throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            applicationConfig = testConfig(true);
            WebSiteRepository websites = new WebSiteRepository(db.dataSource());
            websites.insert(WebSiteRepository.entry("cache_v1:base_data_init_v3", "{bad-json", ""));
            websites.insert(WebSiteRepository.entry("title", "Installed Site", ""));
            websites.insert(WebSiteRepository.entry("author", "Installed Author", ""));

            PublicWebSiteInfo info =
                    ((CacheServiceImpl)
                                    DaggerDataComponent.factory()
                                            .create(
                                                    () -> db.dataSource(),
                                                    applicationConfig::isInstalled)
                                            .cache())
                            .getPublicWebSiteInfo();

            assertEquals("Installed Site", info.getTitle());
            assertEquals("Installed Author", info.getAuthor());
        }
    }

    private static class TestZrLogConfig extends ZrLogConfig {
        private boolean installed;

        private TestZrLogConfig() {
            super(0, null, "");
        }

        @Override
        public boolean isInstalled() {
            return installed;
        }

        @Override
        public DataSourceWrapper configDatabase() {
            return null;
        }

        @Override
        protected TokenService initTokenService() {
            return null;
        }

        @Override
        public List<IPlugin> getBasePluginList() {
            return new Plugins();
        }

        @Override
        public <T extends IPlugin> List<T> getPluginsByClazz(Class<T> pluginClass) {
            return Collections.emptyList();
        }
    }
}

package com.zrlog.business.service;

import static org.junit.Assert.*;

import com.hibegin.common.dao.DAO;
import com.hibegin.common.dao.DataSourceWrapper;
import com.hibegin.common.dao.SqlConvertUtils;
import com.zrlog.business.di.DaggerServiceComponent;
import com.zrlog.business.version.UpgradeVersionHandler;
import com.zrlog.common.CacheService;
import com.zrlog.data.di.DaggerDataComponent;
import com.zrlog.test.support.ZrLogTestDatabase;
import com.zrlog.test.support.ZrLogTestDatabase.DatabaseType;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class DbUpgradeServiceDatabaseTest {

    private final DatabaseType databaseType;
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    public DbUpgradeServiceDatabaseTest(DatabaseType databaseType) {
        this.databaseType = databaseType;
    }

    @Parameterized.Parameters(name = "{0}")
    public static DatabaseType[] databases() {
        return DatabaseType.values();
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private DbUpgradeService upgradeService(DataSourceWrapper source, long version) {
        return DaggerServiceComponent.factory()
                .create(
                        DaggerDataComponent.factory().create(() -> source, () -> true),
                        () -> true,
                        () -> null,
                        () -> null,
                        java.util.Collections::emptyList)
                .databaseUpgrades()
                .create(version);
    }

    @Test
    public void shouldSkipUpgradeWhenDatabaseIsAlreadyAtLatestSqlVersion() throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            db.update(
                    "insert into website(name, value, remark) values(?, ?, ?)",
                    CacheService.ZRLOG_SQL_VERSION_KEY,
                    String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                    "");

            upgradeService(db.dataSource(), UpgradeVersionHandler.SQL_VERSION).tryDoUpgrade();

            assertEquals(
                    String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
        }
    }

    @Test
    public void publicArticleIndexesResumeAfterPartialMigrationWithoutChangingArticles()
            throws Exception {
        try (ZrLogTestDatabase db =
                databaseType == DatabaseType.SQLITE
                        ? ZrLogTestDatabase.openWebApi()
                        : ZrLogTestDatabase.open(databaseType)) {
            for (String index :
                    List.of("log_public_order", "log_public_sticky", "log_public_type", "logId")) {
                db.update("drop index if exists " + index);
            }
            db.update(
                    "insert into log(logId,title,content,sticky) values(1,'Existing','Keep this body',7)");
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "32");
            String sql = bundledUpgradeSql(33);
            List<String> statements =
                    databaseType == DatabaseType.SQLITE
                            ? SqlConvertUtils.doMySQLToSqliteBySqlText(sql)
                            : SqlConvertUtils.extractExecutableSql(sql);
            // Simulate interruption after the first index committed but before the version
            // advanced.
            db.update(statements.get(0));
            upgradeService(db.dataSource(), 32).tryDoUpgrade();
            String indexCount =
                    databaseType == DatabaseType.SQLITE
                            ? "select count(*) from sqlite_master where type='index' and name in ('log_public_order','log_public_sticky','log_public_type','logId')"
                            : "select count(*) from INFORMATION_SCHEMA.INDEXES where lower(INDEX_NAME) in ('log_public_order','log_public_sticky','log_public_type','logid')";
            assertEquals(4L, ((Number) db.scalar(indexCount)).longValue());
            assertEquals("Keep this body", db.scalar("select content from log where logId=1"));
            assertEquals(
                    7L, ((Number) db.scalar("select sticky from log where logId=1")).longValue());
            assertEquals(
                    String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
            // Also tolerate an old version marker when all indexes are already present.
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "32");
            upgradeService(db.dataSource(), 32).tryDoUpgrade();
            assertEquals(4L, ((Number) db.scalar(indexCount)).longValue());
            assertEquals(
                    String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
        }
    }

    @Test
    public void sqliteTokenIdConflictPreservesBothRowsAndAllowsRetry() throws Exception {
        if (databaseType != DatabaseType.SQLITE) return;
        verifyTokenConflictAndRetry(33);
        verifyTokenConflictAndRetry(34);
    }

    private void verifyTokenConflictAndRetry(int version) throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            db.update("drop index if exists user_access_token_identifier");
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, String.valueOf(version));
            String insert =
                    "insert into user_access_token(id,userId,name,tokenHash,scope,resource,authVersion,expiresAt,revoked) values('same',1,'fixture',?,'read','fixture',0,1,0)";
            db.update(insert, "first");
            db.update(insert, "second");
            assertThrows(
                    IllegalStateException.class,
                    () -> upgradeService(db.dataSource(), version).tryDoUpgrade());
            assertEquals(
                    String.valueOf(version),
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
            assertEquals(
                    2L,
                    ((Number) db.scalar("select count(*) from user_access_token where id='same'"))
                            .longValue());
            db.update("update user_access_token set id='other' where tokenHash='second'");
            upgradeService(db.dataSource(), version).tryDoUpgrade();
            assertEquals(
                    String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
            assertThrows(SQLException.class, () -> db.update(insert, "third"));
        }
    }

    @Test
    public void publicationReceiptMigrationKeepsDraftAndEnforcesPerAccountIdempotency()
            throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            db.update("drop table if exists log_publication");
            db.update(
                    "insert into log_draft(log_id,user_id,base_version,draft_json) values(1,1,7,'{}')");
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "34");
            upgradeService(db.dataSource(), 34).tryDoUpgrade();
            String insert =
                    "insert into log_publication(user_id,publish_id,state,started_at) values(?,'same','saving',123)";
            db.update(insert, 1);
            db.update(insert, 2);
            assertThrows(SQLException.class, () -> db.update(insert, 1));
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "34");
            upgradeService(db.dataSource(), 34).tryDoUpgrade();
            assertEquals(
                    "35",
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
            assertEquals(
                    2, ((Number) db.scalar("select count(*) from log_publication")).intValue());
            assertEquals(
                    "{}",
                    db.scalar("select draft_json from log_draft where log_id=1 and user_id=1"));
        }
    }

    @Test
    public void articleDraftMigrationPreservesLiveContentAndResumesWithoutLosingDrafts()
            throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            db.update("drop table if exists log_draft");
            db.update(
                    "insert into log(logId,content,version,rubbish) values(1,'Published',7,false)");
            db.update(
                    "insert into log_version(log_id,article_version,from_version,patch_json) values(1,7,6,'{}')");
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "33");
            upgradeService(db.dataSource(), 33).tryDoUpgrade();
            assertEquals(0L, ((Number) db.scalar("select count(*) from log_draft")).longValue());

            String insert =
                    "insert into log_draft(log_id,user_id,base_version,draft_json) values(?,?,?,?)";
            String draft = "{\"title\":\"Revision\"}";
            db.update(insert, 1, 1, 7, draft);
            db.update(insert, 1, 2, 7, "{}");
            db.update(insert, 2, 1, 0, "{}");
            assertThrows(SQLException.class, () -> db.update(insert, 1, 1, 8, "{}"));
            db.update(
                    "update log_draft set version=version+1 where log_id=1 and user_id=1 and version=0");

            // The DDL may have committed before the version marker was persisted.
            db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "33");
            upgradeService(db.dataSource(), 33).tryDoUpgrade();
            assertEquals(
                    String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
            assertEquals(3L, ((Number) db.scalar("select count(*) from log_draft")).longValue());
            assertEquals(
                    draft,
                    db.scalar(
                            "select draft_json from log_draft where id>0 and log_id=1 and user_id=1 and base_version=7 and version=1"));
            assertEquals(
                    "{}",
                    db.scalar(
                            "select draft_json from log_draft where log_id=1 and user_id=2 and version=0"));
            assertEquals(
                    "Published",
                    db.scalar(
                            "select content from log where logId=1 and version=7 and rubbish=false"));
            assertEquals(
                    "{}",
                    db.scalar(
                            "select patch_json from log_version where log_id=1 and article_version=7 and from_version=6"));
        }
    }

    @Test
    public void shouldSkipUpgradeWhenCurrentSqlVersionIsUnknown() throws Exception {
        try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
            upgradeService(db.dataSource(), -1).tryDoUpgrade();

            assertNull(
                    db.scalar(
                            "select value from website where name=?",
                            CacheService.ZRLOG_SQL_VERSION_KEY));
        }
    }

    @Test
    public void mysqlCharsetMigrationPreservesUnicodeValuesOnOtherBackends() throws Exception {
        String previous = System.getProperty("sws.conf.path");
        File folder =
                writeUpgradeSql(
                        "tables-unicode-conf", bundledUpgradeSql(30).replace("\n", "\r\n"), 30);
        try {
            System.setProperty("sws.conf.path", folder.getAbsolutePath());
            try (ZrLogTestDatabase db =
                    databaseType == DatabaseType.SQLITE
                            ? ZrLogTestDatabase.openWebApi()
                            : ZrLogTestDatabase.open(databaseType)) {
                String value = "桂林🛶、大理🌿，𠮷，字面转义 \\ud83d\\udef6";
                db.putWebsite("existing-unicode", value);
                db.putWebsite("existing-null", null);
                db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "29");
                db.update("insert into tag(text) values(?)", "旅行🛶𠮷");
                upgradeService(db.dataSource(), 29).tryDoUpgrade();
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
                assertEquals(
                        value,
                        db.scalar("select value from website where name=?", "existing-unicode"));
                assertNull(db.scalar("select value from website where name=?", "existing-null"));
                assertEquals(
                        1L,
                        ((Number)
                                        db.scalar(
                                                "select count(*) from website where name=?",
                                                "existing-null"))
                                .longValue());
                assertEquals("旅行🛶𠮷", db.scalar("select text from tag"));
                db.putWebsite("new-unicode", value);
                assertEquals(
                        value, db.scalar("select value from website where name=?", "new-unicode"));
                db.putWebsite(CacheService.ZRLOG_SQL_VERSION_KEY, "29");
                upgradeService(db.dataSource(), 29).tryDoUpgrade();
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
                assertEquals(
                        value, db.scalar("select value from website where name=?", "new-unicode"));
            }
        } finally {
            restoreProperty("sws.conf.path", previous);
        }
    }

    @Test
    public void shouldExecuteMysqlOnlyMigrationForMysqlAndMariaDbSources() throws Exception {
        String previous = System.getProperty("sws.conf.path");
        File folder =
                writeUpgradeSql(
                        "mysql-dialect-conf",
                        "-- dialect: mysql\r\n"
                                + "insert into website(name,value) values('mysql-migration','applied');",
                        30);
        // This fixture advertises MySQL while executing on SQLite: isolate the dialect test's SQL.
        for (int version = 32; version <= UpgradeVersionHandler.SQL_VERSION; version++) {
            writeUpgradeSql(folder, "-- schema already installed by the fixture", version);
        }
        try {
            System.setProperty("sws.conf.path", folder.getAbsolutePath());
            for (String jdbcUrl :
                    List.of("jdbc:mysql://localhost/site", "JDBC:MARIADB://localhost/site")) {
                try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                    Properties properties = db.properties();
                    properties.setProperty("jdbcUrl", jdbcUrl);
                    DataSourceWrapper source =
                            (DataSourceWrapper)
                                    Proxy.newProxyInstance(
                                            DataSourceWrapper.class.getClassLoader(),
                                            new Class[] {DataSourceWrapper.class},
                                            (proxy, method, args) -> {
                                                if ("getDataSourceProperties"
                                                        .equals(method.getName()))
                                                    return properties;
                                                try {
                                                    return method.invoke(db.dataSource(), args);
                                                } catch (InvocationTargetException e) {
                                                    throw e.getCause();
                                                }
                                            });
                    upgradeService(source, 29).tryDoUpgrade();
                    assertEquals(
                            "applied",
                            db.scalar("select value from website where name='mysql-migration'"));
                    assertEquals(
                            String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                            db.scalar(
                                    "select value from website where name=?",
                                    CacheService.ZRLOG_SQL_VERSION_KEY));
                }
            }
        } finally {
            restoreProperty("sws.conf.path", previous);
        }
    }

    @Test
    public void shouldExecutePendingSqlAndPersistLatestSqlVersionUsingConfiguredConfPath()
            throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder =
                writeUpgradeSql(
                        "conf",
                        "insert into website(name, value, remark) values('db.upgrade.marker', 'ok', '');",
                        UpgradeVersionHandler.SQL_VERSION);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                upgradeService(db.dataSource(), UpgradeVersionHandler.SQL_VERSION - 1)
                        .tryDoUpgrade();

                assertEquals(
                        "ok",
                        db.scalar("select value from website where name=?", "db.upgrade.marker"));
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldUpgradeOnlyTheOwningDatabaseWithoutADefaultSource() throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder =
                writeUpgradeSql(
                        "isolated-upgrade-conf",
                        "insert into website(name, value, remark) values('db.upgrade.marker', 'isolated', '');",
                        UpgradeVersionHandler.SQL_VERSION);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase first = ZrLogTestDatabase.open(databaseType);
                    ZrLogTestDatabase second = ZrLogTestDatabase.open(databaseType)) {
                org.junit.Assert.assertNull(DAO.getDefaultDataSource());
                upgradeService(first.dataSource(), UpgradeVersionHandler.SQL_VERSION - 1)
                        .tryDoUpgrade();
                assertEquals(
                        "isolated",
                        first.scalar(
                                "select value from website where name=?", "db.upgrade.marker"));
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        first.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
                assertNull(
                        second.scalar(
                                "select value from website where name=?", "db.upgrade.marker"));
                assertNull(
                        second.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));

                upgradeService(second.dataSource(), UpgradeVersionHandler.SQL_VERSION - 1)
                        .tryDoUpgrade();
                assertEquals(
                        "isolated",
                        second.scalar(
                                "select value from website where name=?", "db.upgrade.marker"));
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        second.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldMigrateArticleExtensionsUsingBundledSql() throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder = writeUpgradeSql("article-extension-conf", bundledUpgradeSql(24), 24);
        writeUpgradeSql(confFolder, bundledUpgradeSql(25), 25);
        writeUpgradeSql(confFolder, bundledUpgradeSql(26), 26);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                db.update("drop table log_extension_index");
                db.update("alter table log drop column extensions");
                db.update("drop index if exists log_public_sticky");
                db.update("alter table log drop column sticky");
                dropPasskeySchema(db);

                upgradeService(db.dataSource(), 23).tryDoUpgrade();

                assertEquals(
                        0L, ((Number) db.scalar("select count(extensions) from log")).longValue());
                assertEquals(
                        0L,
                        ((Number) db.scalar("select count(1) from log_extension_index"))
                                .longValue());
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldAddStickyPriorityToExistingArticlesUsingBundledSql() throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder = writeUpgradeSql("article-sticky-conf", bundledUpgradeSql(25), 25);
        writeUpgradeSql(confFolder, bundledUpgradeSql(26), 26);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                db.update("drop table log_extension_index");
                db.update("alter table log drop column extensions");
                db.update("drop index if exists log_public_sticky");
                db.update("alter table log drop column sticky");
                dropPasskeySchema(db);
                db.update("insert into log(logId, alias) values(?, ?)", 1, "legacy-article");

                upgradeService(db.dataSource(), 23).tryDoUpgrade();

                assertEquals(
                        0L,
                        ((Number) db.scalar("select sticky from log where logId=?", 1))
                                .longValue());
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldAddPasskeySchemaUsingBundledSql() throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder = writeUpgradeSql("passkey-conf", bundledUpgradeSql(26), 26);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                dropPasskeySchema(db);

                upgradeService(db.dataSource(), 25).tryDoUpgrade();

                assertEquals(
                        0L,
                        ((Number) db.scalar("select count(passkeyUserHandle) from user"))
                                .longValue());
                assertEquals(
                        0L, ((Number) db.scalar("select count(1) from user_passkey")).longValue());
                assertEquals(
                        0L,
                        ((Number) db.scalar("select count(1) from user_passkey_challenge"))
                                .longValue());
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));

                db.update(
                        "insert into user(userId, userName, passkeyUserHandle) values(?, ?, ?)",
                        100,
                        "passkey-user",
                        "user-handle");
                assertEquals(
                        "user-handle",
                        db.scalar("select passkeyUserHandle from user where userId=?", 100));
                assertThrows(
                        SQLException.class,
                        () ->
                                db.update(
                                        "insert into user(userId, userName, passkeyUserHandle) values(?, ?, ?)",
                                        101,
                                        "duplicate-handle",
                                        "user-handle"));

                db.update(
                        "insert into user_passkey(userId, credentialIdHash, credentialId, publicKeyCose, "
                                + "origin, rpId, createdAt) values(?, ?, ?, ?, ?, ?, ?)",
                        100,
                        "credential-hash",
                        "credential-id",
                        "public-key",
                        "https://example.com",
                        "example.com",
                        new java.sql.Timestamp(1_754_000_000_000L).toString());
                assertEquals(
                        0L,
                        ((Number)
                                        db.scalar(
                                                "select signatureCount from user_passkey where credentialIdHash=?",
                                                "credential-hash"))
                                .longValue());
                assertThrows(
                        SQLException.class,
                        () ->
                                db.update(
                                        "insert into user_passkey(userId, credentialIdHash, credentialId, publicKeyCose, "
                                                + "origin, rpId, createdAt) values(?, ?, ?, ?, ?, ?, ?)",
                                        100,
                                        "credential-hash",
                                        "other-credential-id",
                                        "other-public-key",
                                        "https://example.com",
                                        "example.com",
                                        new java.sql.Timestamp(1_754_000_000_001L).toString()));

                db.update(
                        "insert into user_passkey_challenge(requestId, ceremony, requestJson, createdAt, expiresAt) "
                                + "values(?, ?, ?, ?, ?)",
                        "request-id",
                        "authentication",
                        "{}",
                        new java.sql.Timestamp(1_754_000_000_000L).toString(),
                        1_754_000_300_000L);
                assertNull(
                        db.scalar(
                                "select userId from user_passkey_challenge where requestId=?",
                                "request-id"));
                assertThrows(
                        SQLException.class,
                        () ->
                                db.update(
                                        "insert into user_passkey_challenge(requestId, ceremony, requestJson, createdAt, expiresAt) "
                                                + "values(?, ?, ?, ?, ?)",
                                        "request-id",
                                        "registration",
                                        "{}",
                                        new java.sql.Timestamp(1_754_000_000_001L).toString(),
                                        1_754_000_300_001L));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldResumePartiallyAppliedArticleExtensionMigrationForWebApi() throws Exception {
        org.junit.Assume.assumeTrue(databaseType == DatabaseType.SQLITE);
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder =
                writeUpgradeSql(
                        "partial-webapi-article-extension",
                        "ALTER TABLE log ADD COLUMN extensions longtext DEFAULT NULL;\n"
                                + "CREATE TABLE IF NOT EXISTS log_extension_index(id integer primary key);\n"
                                + "CREATE INDEX log_extension_article ON log_extension_index(id);\n"
                                + "CREATE INDEX log_extension_filter ON log_extension_index(id);\n",
                        24);
        writeUpgradeSql(confFolder, bundledUpgradeSql(25), 25);
        writeUpgradeSql(confFolder, bundledPasskeyReplaySqlWithoutTableCreation(), 26);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.openWebApi()) {
                db.update("drop index if exists log_public_sticky");
                db.update("alter table log drop column sticky");
                dropPasskeySchema(db);
                preparePartiallyAppliedPasskeySchemaForWebApi(db);

                upgradeService(db.dataSource(), 23).tryDoUpgrade();

                assertEquals(
                        0L, ((Number) db.scalar("select count(extensions) from log")).longValue());
                assertEquals(
                        0L,
                        ((Number) db.scalar("select count(1) from log_extension_index"))
                                .longValue());
                assertEquals(0L, ((Number) db.scalar("select count(sticky) from log")).longValue());
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldConvertArticleExtensionMigrationToD1CompatibleStatements() throws Exception {
        List<String> statements = SqlConvertUtils.doMySQLToSqliteBySqlText(bundledUpgradeSql(24));

        assertEquals(4, statements.size());
        assertTrue(statements.get(1).contains("INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT"));
        assertFalse(statements.get(1).contains("AUTO_INCREMENT"));
        assertFalse(statements.get(1).contains("log_extension_article"));
        assertFalse(statements.get(1).contains("log_extension_filter"));
        assertTrue(
                statements.stream()
                        .anyMatch(sql -> sql.startsWith("CREATE INDEX `log_extension_article`")));
        assertTrue(
                statements.stream()
                        .anyMatch(sql -> sql.startsWith("CREATE INDEX `log_extension_filter`")));
    }

    @Test
    public void shouldConvertPasskeyMigrationToD1CompatibleStatements() throws Exception {
        List<String> statements = SqlConvertUtils.doMySQLToSqliteBySqlText(bundledUpgradeSql(26));
        String convertedSql = String.join("\n", statements);

        assertEquals(9, statements.size());
        assertFalse(convertedSql.contains("AUTO_INCREMENT"));
        assertFalse(convertedSql.contains("ENGINE=InnoDB"));
        assertFalse(convertedSql.contains("bit(1)"));
        assertFalse(convertedSql.contains("DEFAULT b'0'"));
        assertEquals(
                2L,
                statements.stream()
                        .filter(sql -> sql.contains("INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT"))
                        .count());
        assertTrue(
                statements.stream()
                        .anyMatch(
                                sql ->
                                        sql.startsWith(
                                                "CREATE UNIQUE INDEX `user_passkey_handle`")));
        assertTrue(
                statements.stream()
                        .anyMatch(
                                sql ->
                                        sql.startsWith(
                                                "CREATE UNIQUE INDEX `user_passkey_credential_hash`")));
        assertTrue(
                statements.stream()
                        .anyMatch(sql -> sql.startsWith("CREATE INDEX `user_passkey_user`")));
        assertTrue(
                statements.stream()
                        .anyMatch(
                                sql ->
                                        sql.startsWith(
                                                "CREATE UNIQUE INDEX `user_passkey_challenge_request`")));
        assertTrue(
                statements.stream()
                        .anyMatch(
                                sql ->
                                        sql.startsWith(
                                                "CREATE INDEX `user_passkey_challenge_expiry`")));
        assertTrue(
                statements.stream()
                        .anyMatch(
                                sql ->
                                        sql.startsWith(
                                                "CREATE INDEX `user_passkey_challenge_user_ceremony`")));
    }

    @Test
    public void shouldResumeAfterLaterMigrationFailsWithoutReplayingArticleExtensions()
            throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder =
                writeUpgradeSql("resumable-article-migrations", bundledUpgradeSql(24), 24);
        writeUpgradeSql(confFolder, "bad sql statement;", 25);
        writeUpgradeSql(confFolder, bundledUpgradeSql(26), 26);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                db.update("drop table log_extension_index");
                db.update("alter table log drop column extensions");
                db.update("drop index if exists log_public_sticky");
                db.update("alter table log drop column sticky");
                dropPasskeySchema(db);

                assertThrows(
                        IllegalStateException.class,
                        () -> upgradeService(db.dataSource(), 23).tryDoUpgrade());

                assertEquals(
                        "24",
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
                assertEquals(
                        0L, ((Number) db.scalar("select count(extensions) from log")).longValue());

                writeUpgradeSql(confFolder, bundledUpgradeSql(25), 25);
                upgradeService(db.dataSource(), 24).tryDoUpgrade();

                assertEquals(0L, ((Number) db.scalar("select count(sticky) from log")).longValue());
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    @Test
    public void shouldStopUpgradeAndKeepVersionWhenPendingSqlFails() throws Exception {
        String previousConfPath = System.getProperty("sws.conf.path");
        File confFolder =
                writeUpgradeSql(
                        "bad-conf", "bad sql statement;", UpgradeVersionHandler.SQL_VERSION);
        try {
            System.setProperty("sws.conf.path", confFolder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                upgradeService(
                                                db.dataSource(),
                                                UpgradeVersionHandler.SQL_VERSION - 1)
                                        .tryDoUpgrade());

                assertNull(
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previousConfPath);
        }
    }

    private File writeUpgradeSql(String folderName, String sql, int version) throws Exception {
        File confFolder = temporaryFolder.newFolder(folderName);
        writeUpgradeSql(confFolder, sql, version);
        return confFolder;
    }

    private void writeUpgradeSql(File confFolder, String sql, int version) throws Exception {
        File updateSqlFolder = new File(confFolder, "update-sql");
        if (!updateSqlFolder.exists()) {
            assertEquals(true, updateSqlFolder.mkdirs());
        }
        Files.writeString(
                new File(updateSqlFolder, version + ".sql").toPath(), sql, StandardCharsets.UTF_8);
    }

    private String bundledUpgradeSql(int version) throws Exception {
        try (InputStream inputStream =
                DbUpgradeServiceDatabaseTest.class.getResourceAsStream(
                        "/conf/update-sql/" + version + ".sql")) {
            if (inputStream == null) {
                throw new IllegalStateException("bundled upgrade SQL not found");
            }
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String bundledPasskeyReplaySqlWithoutTableCreation() throws Exception {
        return SqlConvertUtils.extractExecutableSql(bundledUpgradeSql(26)).stream()
                .filter(sql -> !sql.startsWith("CREATE TABLE"))
                .collect(Collectors.joining(";\n", "", ";\n"));
    }

    private void dropPasskeySchema(ZrLogTestDatabase db) throws SQLException {
        dropAccountSchema(db);
        db.update("drop table if exists user_passkey_challenge");
        db.update("drop table if exists user_passkey");
        db.update("drop index if exists user_passkey_handle");
        db.update("alter table user drop column passkeyUserHandle");
    }

    private void dropAccountSchema(ZrLogTestDatabase db) throws SQLException {
        db.update("drop table if exists user_access_token");
        db.update("drop table if exists oauth_credential");
        db.update("drop table if exists oauth_grant");
        db.update("drop table if exists oauth_client");
        // The installer SNAPSHOT may still contain the schema from before migration 27.
        dropUserColumnIfPresent(db, "role");
        dropUserColumnIfPresent(db, "enabled");
        dropUserColumnIfPresent(db, "authVersion");
        dropUserColumnIfPresent(db, "preferences");
    }

    private void dropUserColumnIfPresent(ZrLogTestDatabase db, String column) throws SQLException {
        boolean exists =
                db.dataSource()
                        .getQueryRunner()
                        .query(
                                "select * from user where 1=0",
                                resultSet -> {
                                    ResultSetMetaData metadata = resultSet.getMetaData();
                                    for (int i = 1; i <= metadata.getColumnCount(); i++) {
                                        if (column.equalsIgnoreCase(metadata.getColumnName(i))) {
                                            return true;
                                        }
                                    }
                                    return false;
                                });
        if (exists) {
            db.update("alter table user drop column " + column);
        }
    }

    @Test
    public void shouldPreserveExistingUsersAndCreateOneOwnerWithOAuthTables() throws Exception {
        String previous = System.getProperty("sws.conf.path");
        File folder = writeUpgradeSql("accounts-conf", bundledUpgradeSql(27), 27);
        try {
            System.setProperty("sws.conf.path", folder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                dropAccountSchema(db);
                db.update("insert into user(userId,userName) values(?,?)", 1, "existing");
                db.update("insert into user(userId,userName) values(?,?)", 2, "second");
                upgradeService(db.dataSource(), 26).tryDoUpgrade();
                assertEquals("owner", db.scalar("select role from user where userId=1"));
                assertEquals("admin", db.scalar("select role from user where userId=2"));
                assertEquals(
                        0,
                        ((Number) db.scalar("select authVersion from user where userId=1"))
                                .intValue());
                db.update(
                        "insert into oauth_client(clientId,name,redirectUris) values(?,?,?)",
                        "app",
                        "Application",
                        "[]");
                assertThrows(
                        SQLException.class,
                        () ->
                                db.update(
                                        "insert into oauth_client(clientId,name,redirectUris) values(?,?,?)",
                                        "app",
                                        "Duplicate",
                                        "[]"));
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
            }
        } finally {
            restoreProperty("sws.conf.path", previous);
        }
    }

    @Test
    public void shouldAddEmptyPreferencesWithoutChangingExistingIdentity() throws Exception {
        String previous = System.getProperty("sws.conf.path");
        File folder = writeUpgradeSql("preferences-conf", bundledUpgradeSql(28), 28);
        try {
            System.setProperty("sws.conf.path", folder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                dropUserColumnIfPresent(db, "preferences");
                db.update("drop table if exists user_access_token");
                db.update(
                        "insert into user(userId,userName,role,authVersion) values(?,?,?,?)",
                        1,
                        "existing",
                        "author",
                        7);
                upgradeService(db.dataSource(), 27).tryDoUpgrade();
                assertNull(db.scalar("select preferences from user where userId=1"));
                assertEquals("author", db.scalar("select role from user where userId=1"));
                assertEquals(
                        7,
                        ((Number) db.scalar("select authVersion from user where userId=1"))
                                .intValue());
                db.update(
                        "update user set preferences=? where userId=1", "{\"language\":\"en_US\"}");
                upgradeService(db.dataSource(), 28).tryDoUpgrade();
                assertEquals(
                        "{\"language\":\"en_US\"}",
                        db.scalar("select preferences from user where userId=1"));
            }
        } finally {
            restoreProperty("sws.conf.path", previous);
        }
    }

    @Test
    public void shouldAddPersonalTokensWithoutChangingAccountsOrOAuthGrants() throws Exception {
        String previous = System.getProperty("sws.conf.path");
        File folder = writeUpgradeSql("personal-token-conf", bundledUpgradeSql(29), 29);
        try {
            System.setProperty("sws.conf.path", folder.getAbsolutePath());
            try (ZrLogTestDatabase db = ZrLogTestDatabase.open(databaseType)) {
                db.update("drop table if exists user_access_token");
                db.update(
                        "insert into user(userId,userName,role,authVersion) values(?,?,?,?)",
                        1,
                        "existing",
                        "author",
                        7);
                upgradeService(db.dataSource(), 28).tryDoUpgrade();
                assertEquals(
                        String.valueOf(UpgradeVersionHandler.SQL_VERSION),
                        db.scalar(
                                "select value from website where name=?",
                                CacheService.ZRLOG_SQL_VERSION_KEY));
                assertEquals(
                        7,
                        ((Number) db.scalar("select authVersion from user where userId=1"))
                                .intValue());
                db.update(
                        "insert into user_access_token(id,userId,name,tokenHash,scope,resource,authVersion,createdAt,expiresAt) values(?,?,?,?,?,?,?,?,?)",
                        "token-id",
                        1,
                        "Assistant",
                        "hash",
                        "articles:read",
                        "https://example.com/mcp",
                        7,
                        new java.sql.Timestamp(1L).toString(),
                        100L);
                assertThrows(
                        SQLException.class,
                        () ->
                                db.update(
                                        "insert into user_access_token(id,userId,name,tokenHash,scope,resource,authVersion,createdAt,expiresAt) values(?,?,?,?,?,?,?,?,?)",
                                        "other-id",
                                        1,
                                        "Other",
                                        "hash",
                                        "articles:read",
                                        "https://example.com/mcp",
                                        7,
                                        new java.sql.Timestamp(1L).toString(),
                                        100L));
                upgradeService(db.dataSource(), 29).tryDoUpgrade();
                assertEquals(
                        "Assistant",
                        db.scalar("select name from user_access_token where id=?", "token-id"));
            }
        } finally {
            restoreProperty("sws.conf.path", previous);
        }
    }

    private void preparePartiallyAppliedPasskeySchemaForWebApi(ZrLogTestDatabase db)
            throws Exception {
        for (String sql : SqlConvertUtils.doMySQLToSqliteBySqlText(bundledUpgradeSql(26))) {
            if (sql.startsWith("CREATE TABLE")
                    || sql.startsWith("ALTER TABLE")
                    || sql.startsWith("CREATE UNIQUE INDEX `user_passkey_handle`")) {
                db.update(sql);
            }
        }
    }
}

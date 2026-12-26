package com.zrlog.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.zrlog.common.Constants;
import java.io.File;
import java.nio.file.Files;
import java.util.Properties;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class MySqlConfigurationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static final String BASE = "jdbc:mysql://127.0.0.1:3306/utf8_site";
    private static final String OLD = "com.mysql.jdbc.Driver";
    private static final String CURRENT = "com.mysql.cj.jdbc.Driver";

    private File write(String driver, String url) throws Exception {
        File file = temporary.newFile();
        Files.writeString(
                file.toPath(),
                "# custom settings\ndriverClass=" + driver + "\njdbcUrl=" + url + "\n");
        return file;
    }

    private Properties migrate(File file) throws Exception {
        DbUtils.handleMySQLDbProperties(file, DbUtils.getDbProp(file));
        return DbUtils.getDbProp(file);
    }

    @Test
    public void explicitOptionsRemainByteForByteUnchanged() throws Exception {
        String url =
                "jdbc:mysql://127.0.0.1/copy41?sslMode=VERIFY_IDENTITY&characterEncoding=UTF-8&serverTimezone=Asia%2FShanghai";
        File file = write(CURRENT, url);
        byte[] original = Files.readAllBytes(file.toPath());
        assertEquals(url, migrate(file).getProperty("jdbcUrl"));
        assertArrayEquals(original, Files.readAllBytes(file.toPath()));
    }

    @Test
    public void legacyDriverCanUpgradeWithoutDroppingOptions() throws Exception {
        String url = BASE + "?useSSL=true&rewriteBatchedStatements=true&connectionTimeZone=GMT";
        var properties = migrate(write(OLD, url));
        assertEquals(CURRENT, properties.getProperty("driverClass"));
        assertEquals(url, properties.getProperty("jdbcUrl"));
    }

    @Test
    public void bareLegacyUrlsGetDefaultsOnlyOnce() throws Exception {
        for (String url : new String[] {BASE, BASE + "?"}) {
            var file = write(OLD, url);
            var settings = migrate(file);
            assertEquals(CURRENT, settings.getProperty("driverClass"));
            assertEquals(BASE + "?" + Constants.MYSQL_JDBC_PARAMS, settings.getProperty("jdbcUrl"));
            assertFalse(settings.getProperty("jdbcUrl").contains("serverTimezone="));
            assertFalse(settings.getProperty("jdbcUrl").contains("connectionTimeZone="));
            assertEquals(settings, migrate(file));
        }
    }
}

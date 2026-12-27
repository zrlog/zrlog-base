package com.zrlog.business.util;

import static org.junit.Assert.*;

import com.hibegin.common.dao.DataSourceWrapper;
import com.hibegin.common.dao.DatabaseConnectPoolInfo;
import com.hibegin.common.util.SystemType;
import com.hibegin.common.util.http.handle.CloseResponseHandle;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpResponse;
import com.hibegin.http.server.util.PathUtil;
import com.sun.net.httpserver.HttpServer;
import com.zrlog.business.plugin.PluginCorePlugin;
import com.zrlog.business.plugin.StaticSitePlugin;
import com.zrlog.business.plugin.type.StaticSiteType;
import com.zrlog.business.rest.base.UpgradeWebSiteInfo;
import com.zrlog.business.service.WebsiteKvService;
import com.zrlog.business.updater.AutoUpgradeVersionType;
import com.zrlog.common.CacheService;
import com.zrlog.common.TokenService;
import com.zrlog.common.ZrLogConfig;
import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.dto.TypeDTO;
import com.zrlog.common.cache.dto.UserBasicDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.common.vo.AdminTokenVO;
import com.zrlog.common.vo.PublicWebSiteInfo;
import com.zrlog.data.repository.WebSiteRepository;
import com.zrlog.plugin.IPlugin;
import com.zrlog.plugin.Plugins;
import com.zrlog.util.BlogBuildInfoUtil;
import com.zrlog.util.ExecutionDeadline;
import com.zrlog.web.WebSiteInfoProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.CRC32;
import org.apache.commons.dbutils.QueryRunner;
import org.apache.commons.dbutils.ResultSetHandler;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ServiceUtilityFallbackTest {

    private final Logger cmdLogger = Logger.getLogger(CmdUtil.class.getName());
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();
    private DataSourceWrapper queryDataSource;
    private com.zrlog.common.ZrLogConfig applicationConfig;
    private Level previousLevel;
    private boolean previousUseParentHandlers;

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for async cache update");
    }

    private static HttpRequest request(String scheme) {
        return (HttpRequest)
                Proxy.newProxyInstance(
                        ServiceUtilityFallbackTest.class.getClassLoader(),
                        new Class[] {HttpRequest.class},
                        (proxy, method, args) -> {
                            if ("getScheme".equals(method.getName())) {
                                return scheme;
                            }
                            if ("toString".equals(method.getName())) {
                                return "HttpRequestProxy";
                            }
                            return null;
                        });
    }

    private static byte[] pluginCoreJar() throws IOException {
        byte[] entryBody = "zrlog-plugin-core".getBytes(StandardCharsets.UTF_8);
        CRC32 crc32 = new CRC32();
        crc32.update(entryBody);
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (JarOutputStream jarOutputStream = new JarOutputStream(outputStream)) {
            JarEntry entry = new JarEntry("com/zrlog/plugincore/server/Application.class");
            entry.setMethod(JarEntry.STORED);
            entry.setSize(entryBody.length);
            entry.setCompressedSize(entryBody.length);
            entry.setCrc(crc32.getValue());
            jarOutputStream.putNextEntry(entry);
            jarOutputStream.write(entryBody);
            jarOutputStream.closeEntry();
        }
        return outputStream.toByteArray();
    }

    private static byte[] pluginCoreJarWithInvalidEntryCrc() throws IOException {
        byte[] jar = pluginCoreJar();
        byte[] entryBody = "zrlog-plugin-core".getBytes(StandardCharsets.UTF_8);
        int entryOffset = indexOf(jar, entryBody);
        if (entryOffset < 0) {
            throw new IOException("test JAR entry was not stored verbatim");
        }
        jar[entryOffset] ^= 1;
        return jar;
    }

    private static byte[] nativeElf() {
        byte[] executable = new byte[256];
        executable[0] = 0x7f;
        executable[1] = 'E';
        executable[2] = 'L';
        executable[3] = 'F';
        executable[4] = 2;
        executable[5] = 1;
        executable[6] = 1;
        ByteBuffer header = ByteBuffer.wrap(executable).order(ByteOrder.LITTLE_ENDIAN);
        header.putShort(16, (short) 2);
        header.putShort(18, (short) 62);
        header.putInt(20, 1);
        header.putLong(32, 64);
        header.putShort(52, (short) 64);
        header.putShort(54, (short) 56);
        header.putShort(56, (short) 1);
        header.putInt(64, 1);
        header.putInt(68, 5);
        header.putLong(72, 0);
        header.putLong(96, executable.length);
        header.putLong(104, executable.length);
        header.putLong(112, 4096);
        return executable;
    }

    private static byte[] nativePortableExecutable() {
        byte[] executable = new byte[512];
        ByteBuffer header = ByteBuffer.wrap(executable).order(ByteOrder.LITTLE_ENDIAN);
        header.putShort(0, (short) 0x5a4d);
        header.putInt(60, 0x80);
        header.putInt(0x80, 0x00004550);
        header.putShort(0x84, (short) 0x8664);
        header.putShort(0x86, (short) 1);
        header.putShort(0x94, (short) 0xf0);
        header.putShort(0x98, (short) 0x20b);
        int section = 0x188;
        header.putInt(section + 16, 64);
        header.putInt(section + 20, 448);
        return executable;
    }

    private static byte[] nativeMachO() {
        byte[] executable = new byte[128];
        ByteBuffer header = ByteBuffer.wrap(executable).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(0, 0xfeedfacf);
        header.putInt(4, 0x0100000c);
        header.putInt(8, 0);
        header.putInt(12, 2);
        header.putInt(16, 1);
        header.putInt(20, 72);
        header.putInt(32, 0x19);
        header.putInt(36, 72);
        header.putLong(72, 0);
        header.putLong(80, executable.length);
        return executable;
    }

    private static String md5(byte[] body) {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        StringBuilder value = new StringBuilder(32);
        for (byte part : digest.digest(body)) {
            value.append(String.format(Locale.ROOT, "%02x", part & 0xff));
        }
        return value.toString();
    }

    private static int indexOf(byte[] value, byte[] pattern) {
        for (int index = 0; index <= value.length - pattern.length; index++) {
            int patternIndex = 0;
            while (patternIndex < pattern.length
                    && value[index + patternIndex] == pattern[patternIndex]) {
                patternIndex++;
            }
            if (patternIndex == pattern.length) {
                return index;
            }
        }
        return -1;
    }

    private static HttpServer startDownloadServer(
            String fileName, int statusCode, long contentLength, byte[] body) throws IOException {
        return startDownloadServer(fileName, statusCode, contentLength, body, null);
    }

    private static HttpServer startDownloadServer(
            String fileName,
            int statusCode,
            long contentLength,
            byte[] body,
            AtomicInteger requestCount)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/plugin/core/" + fileName,
                exchange -> {
                    if (requestCount != null) {
                        requestCount.incrementAndGet();
                    }
                    exchange.sendResponseHeaders(statusCode, contentLength);
                    try {
                        exchange.getResponseBody().write(body);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        return server;
    }

    private static HttpServer startNativeDownloadServer(
            String fileName, long contentLength, byte[] body, String checksum) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/plugin/core/" + fileName,
                exchange -> {
                    exchange.sendResponseHeaders(200, contentLength);
                    try {
                        exchange.getResponseBody().write(body);
                    } finally {
                        exchange.close();
                    }
                });
        byte[] checksumBody = (checksum + "  " + fileName + "\n").getBytes(StandardCharsets.UTF_8);
        server.createContext(
                "/plugin/core/" + fileName + ".md5",
                exchange -> {
                    exchange.sendResponseHeaders(200, checksumBody.length);
                    try {
                        exchange.getResponseBody().write(checksumBody);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        return server;
    }

    private static void assertNoPluginCoreDownloadParts(File pluginsFolder) {
        File[] downloadParts =
                pluginsFolder.listFiles(
                        (dir, name) -> name.startsWith("plugin-core") && name.endsWith(".part"));
        assertNotNull(downloadParts);
        assertEquals(0, downloadParts.length);
    }

    private static String setBlogBuildInfoString(String fieldName, String value) throws Exception {
        Field field = BlogBuildInfoUtil.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        String previous = (String) field.get(null);
        field.set(null, value);
        return previous;
    }

    private static DataSourceWrapper dataSource(QueryRunner queryRunner) {
        return (DataSourceWrapper)
                Proxy.newProxyInstance(
                        ServiceUtilityFallbackTest.class.getClassLoader(),
                        new Class[] {DataSourceWrapper.class},
                        (proxy, method, args) -> {
                            if ("getQueryRunner".equals(method.getName())) {
                                return queryRunner;
                            }
                            if ("getDataSourceProperties".equals(method.getName())) {
                                return new Properties();
                            }
                            if ("getDatabaseConnectPoolInfo".equals(method.getName())) {
                                return new DatabaseConnectPoolInfo(0, 0);
                            }
                            if ("getDbInfo".equals(method.getName())) {
                                return "test-db";
                            }
                            if ("isWebApi".equals(method.getName())
                                    || "isDev".equals(method.getName())) {
                                return false;
                            }
                            if ("toString".equals(method.getName())) {
                                return "DataSourceWrapperProxy";
                            }
                            Class<?> returnType = method.getReturnType();
                            if (returnType == boolean.class) {
                                return false;
                            }
                            if (returnType == int.class) {
                                return 0;
                            }
                            if (returnType == long.class) {
                                return 0L;
                            }
                            return null;
                        });
    }

    @Before
    public void setUp() {
        previousLevel = cmdLogger.getLevel();
        previousUseParentHandlers = cmdLogger.getUseParentHandlers();
        cmdLogger.setUseParentHandlers(false);
        cmdLogger.setLevel(Level.OFF);
    }

    @After
    public void tearDown() {
        cmdLogger.setLevel(previousLevel);
        cmdLogger.setUseParentHandlers(previousUseParentHandlers);
    }

    @Test
    public void shouldReturnEmptyOutputWhenCommandCannotStart() {
        InputStream[] streams = CmdUtil.getCmdInputStream("/path/to/missing-zrlog-command");

        assertNull(streams[0]);
        assertNull(streams[1]);
        assertEquals("zrlog", CmdUtil.sendCmd("printf", "zrlog"));
        assertNotNull(new PluginCoreUtils());
        assertNotNull(new ControllerUtil());
    }

    @Test
    public void shouldParseLinuxPidFromNetstatOutput() {
        String output =
                "Active Internet connections (servers and established)\n"
                        + "Proto Recv-Q Send-Q Local Address           Foreign Address         State       PID/Program name\n"
                        + "tcp        0      0 0.0.0.0:8080            0.0.0.0:*               LISTEN      1234/java\n"
                        + "tcp        0      0 127.0.0.1:not-a-port    0.0.0.0:*               LISTEN      4321/java\n";

        assertEquals(1234, CmdUtil.findPidByPort(output, 8080, SystemType.LINUX));
        assertEquals(-1, CmdUtil.findPidByPort(output, 9090, SystemType.LINUX));
    }

    @Test
    public void shouldIgnoreMissingOrNonLinuxPidFromNetstatOutput() {
        String windowsStyleOutput =
                "Active Connections\n"
                        + "Proto  Local Address          Foreign Address        State\n"
                        + "TCP    0.0.0.0:8080           0.0.0.0:0              LISTENING\n";
        String shortLinuxOutput =
                "Active Internet connections (servers and established)\n"
                        + "Proto Recv-Q Send-Q Local Address Foreign Address State PID/Program name\n"
                        + "tcp 0 0\n";
        String linuxWithoutPidOutput =
                "Active Internet connections (servers and established)\n"
                        + "Proto Recv-Q Send-Q Local Address           Foreign Address         State       PID/Program name\n"
                        + "tcp        0      0 0.0.0.0:8080            0.0.0.0:*               LISTEN      -\n";
        String linuxWithoutPortOutput =
                "Active Internet connections (servers and established)\n"
                        + "Proto Recv-Q Send-Q Local Address           Foreign Address         State       PID/Program name\n"
                        + "tcp        0      0 0.0.0.0                 0.0.0.0:*               LISTEN      1234/java\n";

        assertEquals(-1, CmdUtil.findPidByPort(null, 8080, SystemType.LINUX));
        assertEquals(-1, CmdUtil.findPidByPort("", 8080, SystemType.LINUX));
        assertEquals(-1, CmdUtil.findPidByPort(windowsStyleOutput, 8080, SystemType.WINDOWS));
        assertEquals(-1, CmdUtil.findPidByPort(shortLinuxOutput, 8080, SystemType.LINUX));
        assertEquals(-1, CmdUtil.findPidByPort(linuxWithoutPidOutput, 8080, SystemType.LINUX));
        assertEquals(-1, CmdUtil.findPidByPort(linuxWithoutPortOutput, 8080, SystemType.LINUX));
    }

    @Test
    public void shouldKillFoundPidByPortThroughInjectedHandlers() {
        AtomicInteger killedPid = new AtomicInteger(-1);

        CmdUtil.killProcByPort(
                8080,
                port -> {
                    assertEquals(8080, port);
                    return 1234;
                },
                killedPid::set);

        assertEquals(1234, killedPid.get());
    }

    @Test
    public void shouldIgnoreMissingPidAndSwallowKillErrors() {
        AtomicInteger killedPid = new AtomicInteger(-1);

        CmdUtil.killProcByPort(8080, port -> -1, killedPid::set);
        CmdUtil.killProcByPort(
                8080,
                port -> {
                    throw new IllegalStateException("find failed");
                },
                killedPid::set);
        CmdUtil.killProcByPort(
                8080,
                port -> 1234,
                pid -> {
                    throw new IllegalStateException("kill failed");
                });

        assertEquals(-1, killedPid.get());
        assertNotNull(new CmdUtil());
    }

    @Test
    public void shouldReturnExistingPluginCoreFileWithoutDownload() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        byte[] pluginCoreJar = pluginCoreJar();
        HttpServer server =
                startDownloadServer(
                        "plugin-core.jar", 200, pluginCoreJar.length, pluginCoreJar, requestCount);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core").toFile();
        File pluginCore = new File(pluginsFolder, "plugin-core.jar");
        Files.write(pluginCore.toPath(), pluginCoreJar);
        try {
            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(pluginsFolder.getAbsolutePath());

            assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
            assertArrayEquals(pluginCoreJar, Files.readAllBytes(result.toPath()));
            assertEquals(0, requestCount.get());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldDownloadPluginCoreFileFromConfiguredResourceHost() throws Exception {
        byte[] body = pluginCoreJar();
        HttpServer server = startDownloadServer("plugin-core.jar", 200, body.length, body);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-download").toFile();

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(pluginsFolder.getAbsolutePath());

            assertEquals("plugin-core.jar", result.getName());
            assertArrayEquals(body, Files.readAllBytes(result.toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test(timeout = 5000)
    public void waitingForCoreDownloadExpiresWithoutCancellingTheOwner() throws Exception {
        byte[] jar = pluginCoreJar();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/plugin/core/plugin-core.jar",
                exchange -> {
                    requests.incrementAndGet();
                    try {
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().write(jar, 0, 2);
                        exchange.getResponseBody().flush();
                        entered.countDown();
                        release.await();
                        exchange.getResponseBody().write(jar, 2, jar.length - 2);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        String previous =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        File folder = temporaryFolder.newFolder("download-owner");
        java.util.concurrent.CompletableFuture<File> owner = null;
        try {
            owner =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            folder.toString(),
                                            ExecutionDeadline.afterMillis(4000)));
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            RuntimeException failure =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            folder.toString(), ExecutionDeadline.afterMillis(150)));
            assertTrue(failure.getCause() instanceof java.net.http.HttpTimeoutException);
            assertFalse(owner.isDone());
            assertEquals(1, requests.get());
            release.countDown();
            assertArrayEquals(
                    jar,
                    Files.readAllBytes(
                            owner.get(2, java.util.concurrent.TimeUnit.SECONDS).toPath()));
            assertNoPluginCoreDownloadParts(folder);
        } finally {
            release.countDown();
            try {
                if (owner != null) owner.get(2, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                setBlogBuildInfoString("resourceDownloadUrl", previous);
                server.stop(0);
            }
        }
    }

    @Test(timeout = 5000)
    public void nativeChecksumAndArtifactShareOneDownloadDeadline() throws Exception {
        String fileName = "plugin-core-Linux-x86_64.bin";
        byte[] artifact = nativeElf();
        byte[] checksum = (md5(artifact) + "  " + fileName + "\n").getBytes(StandardCharsets.UTF_8);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/plugin/core/",
                exchange -> {
                    requests.incrementAndGet();
                    try {
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().flush();
                        Thread.sleep(600);
                        exchange.getResponseBody()
                                .write(
                                        exchange.getRequestURI().getPath().endsWith(".md5")
                                                ? checksum
                                                : artifact);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } catch (IOException disconnected) {
                        /* The shared deadline closes the artifact transfer. */
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        String previous =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        File folder = temporaryFolder.newFolder("native-download-budget");
        try {
            RuntimeException failure =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            folder.toString(),
                                            true,
                                            "Linux-x86_64",
                                            ExecutionDeadline.afterMillis(1000)));
            assertTrue(failure.getCause() instanceof java.net.http.HttpTimeoutException);
            assertEquals(2, requests.get());
            assertFalse(new File(folder, fileName).exists());
            assertFalse(new File(folder, fileName + ".md5").exists());
            assertNoPluginCoreDownloadParts(folder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previous);
            server.stop(0);
        }
    }

    @Test
    public void shouldWrapPluginCoreDownloadFailure() throws Exception {
        int unusedPort;
        try (java.net.ServerSocket serverSocket = new java.net.ServerSocket(0)) {
            unusedPort = serverSocket.getLocalPort();
        }
        String previousResourceDownloadUrl =
                setBlogBuildInfoString("resourceDownloadUrl", "http://127.0.0.1:" + unusedPort);
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-download-fail").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath()));

            assertTrue(thrown.getMessage().contains("download plugin core error"));
            assertFalse(new File(pluginsFolder, "plugin-core.jar").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
        }
    }

    @Test
    public void shouldReplaceInvalidPluginCoreJarAfterSuccessfulDownload() throws Exception {
        byte[] body = pluginCoreJar();
        HttpServer server = startDownloadServer("plugin-core.jar", 200, body.length, body);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-invalid").toFile();
            File pluginCore = new File(pluginsFolder, "plugin-core.jar");
            Files.writeString(pluginCore.toPath(), "truncated-jar", StandardCharsets.UTF_8);

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(pluginsFolder.getAbsolutePath());

            assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
            assertArrayEquals(body, Files.readAllBytes(result.toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldKeepExistingInvalidPluginCoreWhenReplacementDownloadFails() throws Exception {
        int unusedPort;
        try (java.net.ServerSocket serverSocket = new java.net.ServerSocket(0)) {
            unusedPort = serverSocket.getLocalPort();
        }
        String previousResourceDownloadUrl =
                setBlogBuildInfoString("resourceDownloadUrl", "http://127.0.0.1:" + unusedPort);
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-invalid-download-fail").toFile();
            File pluginCore = new File(pluginsFolder, "plugin-core.jar");
            byte[] invalidJar = "truncated-jar".getBytes(StandardCharsets.UTF_8);
            Files.write(pluginCore.toPath(), invalidJar);

            assertThrows(
                    RuntimeException.class,
                    () ->
                            PluginCoreUtils.tryDownloadPluginCoreFile(
                                    pluginsFolder.getAbsolutePath()));

            assertTrue(pluginCore.isFile());
            assertArrayEquals(invalidJar, Files.readAllBytes(pluginCore.toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
        }
    }

    @Test
    public void shouldRemoveStalePluginCorePartWithoutTouchingOtherFiles() throws Exception {
        byte[] body = pluginCoreJar();
        HttpServer server = startDownloadServer("plugin-core.jar", 200, body.length, body);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-stale-part").toFile();
            File stalePart = new File(pluginsFolder, "plugin-core.jar.999999999.12345.part");
            File unrelatedPart = new File(pluginsFolder, "other-plugin.jar.999999999.12345.part");
            Files.writeString(stalePart.toPath(), "stale", StandardCharsets.UTF_8);
            Files.writeString(unrelatedPart.toPath(), "keep", StandardCharsets.UTF_8);

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(pluginsFolder.getAbsolutePath());

            assertArrayEquals(body, Files.readAllBytes(result.toPath()));
            assertFalse(stalePart.exists());
            assertTrue(unrelatedPart.isFile());
            assertEquals("keep", Files.readString(unrelatedPart.toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldPreservePluginCorePartOwnedByCurrentProcess() throws Exception {
        File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-live-part").toFile();
        File pluginCore = new File(pluginsFolder, "plugin-core.jar");
        Files.write(pluginCore.toPath(), pluginCoreJar());
        File livePart =
                new File(
                        pluginsFolder,
                        "plugin-core.jar." + ProcessHandle.current().pid() + ".active.part");
        Files.writeString(livePart.toPath(), "in-progress", StandardCharsets.UTF_8);

        File result = PluginCoreUtils.tryDownloadPluginCoreFile(pluginsFolder.getAbsolutePath());

        assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
        assertTrue(livePart.isFile());
        assertEquals("in-progress", Files.readString(livePart.toPath()));
    }

    @Test
    public void shouldPreserveNativeChecksumPartOwnedByCurrentProcess() throws Exception {
        File pluginsFolder =
                Files.createTempDirectory("zrlog-plugin-core-live-checksum-part").toFile();
        File pluginCore = new File(pluginsFolder, "plugin-core-Linux-x86_64.bin");
        Files.write(pluginCore.toPath(), nativeElf());
        File livePart =
                new File(
                        pluginsFolder,
                        pluginCore.getName()
                                + ".md5."
                                + ProcessHandle.current().pid()
                                + ".active.part");
        Files.writeString(livePart.toPath(), "in-progress", StandardCharsets.UTF_8);

        File result =
                PluginCoreUtils.tryDownloadPluginCoreFile(
                        pluginsFolder.getAbsolutePath(), true, "Linux-x86_64");

        assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
        assertTrue(livePart.isFile());
        assertEquals("in-progress", Files.readString(livePart.toPath()));
    }

    @Test
    public void shouldRejectPluginCoreJarWithInvalidEntryCrcWithoutPublishingIt() throws Exception {
        byte[] body = pluginCoreJarWithInvalidEntryCrc();
        HttpServer server = startDownloadServer("plugin-core.jar", 200, body.length, body);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-invalid-crc").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath()));

            assertTrue(thrown.getMessage().contains("download plugin core error"));
            assertFalse(new File(pluginsFolder, "plugin-core.jar").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldRejectTruncatedPluginCoreJarWithoutPublishingIt() throws Exception {
        byte[] completeBody = pluginCoreJar();
        byte[] partialBody = Arrays.copyOf(completeBody, completeBody.length / 2);
        HttpServer server =
                startDownloadServer("plugin-core.jar", 200, completeBody.length, partialBody);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-truncated").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath()));

            assertTrue(thrown.getMessage().contains("download plugin core error"));
            assertFalse(new File(pluginsFolder, "plugin-core.jar").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldRejectHttpErrorWithoutPublishingPluginCoreJar() throws Exception {
        byte[] body = "unavailable".getBytes(StandardCharsets.UTF_8);
        HttpServer server = startDownloadServer("plugin-core.jar", 503, body.length, body);
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-http-error").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath()));

            assertTrue(thrown.getMessage().contains("HTTP 503"));
            assertFalse(new File(pluginsFolder, "plugin-core.jar").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldBuildDefaultPluginCoreFileName() throws Exception {
        File file = PluginCoreUtils.getPluginFileName("/plugins", false, "");

        assertEquals(new File("/plugins/plugin-core.jar"), file);
    }

    @Test
    public void shouldBuildNativePluginCoreFileNameByFileArch() throws Exception {
        assertEquals(
                new File("/plugins/plugin-core-Linux-x86_64.bin"),
                PluginCoreUtils.getPluginFileName("/plugins", true, "Linux-x86_64"));
        assertEquals(
                new File("/plugins/plugin-core-Windows-x86_64.exe"),
                PluginCoreUtils.getPluginFileName("/plugins", true, "Windows-x86_64"));
    }

    @Test
    public void shouldMarkExistingNativePluginCoreBinExecutableWithoutDownload() throws Exception {
        File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-native").toFile();
        File pluginCore = new File(pluginsFolder, "plugin-core-Linux-x86_64.bin");
        byte[] body = nativeElf();
        Files.write(pluginCore.toPath(), body);
        assertTrue(pluginCore.setExecutable(false, false));
        assertFalse(pluginCore.canExecute());

        File result =
                PluginCoreUtils.tryDownloadPluginCoreFile(
                        pluginsFolder.getAbsolutePath(), true, "Linux-x86_64");

        assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
        assertArrayEquals(body, Files.readAllBytes(result.toPath()));
        assertTrue(pluginCore.canExecute());
    }

    @Test
    public void shouldPreserveExistingNativePluginCoreExecutablePermissions() throws Exception {
        Path pluginsFolder = temporaryFolder.newFolder("executable-core").toPath();
        org.junit.Assume.assumeTrue(
                Files.getFileStore(pluginsFolder).supportsFileAttributeView("posix"));
        Path pluginCore = pluginsFolder.resolve("plugin-core-Linux-x86_64.bin");
        byte[] body = nativeElf();
        Files.write(pluginCore, body);
        var permissions = PosixFilePermissions.fromString("r-x------");
        Files.setPosixFilePermissions(pluginCore, permissions);

        File result =
                PluginCoreUtils.tryDownloadPluginCoreFile(
                        pluginsFolder.toString(), true, "Linux-x86_64");

        assertEquals(pluginCore.toFile().getCanonicalFile(), result.getCanonicalFile());
        assertArrayEquals(body, Files.readAllBytes(pluginCore));
        assertEquals(permissions, Files.getPosixFilePermissions(pluginCore));
    }

    @Test
    public void shouldReplaceExistingNonemptyTruncatedNativePluginCore() throws Exception {
        String fileName = "plugin-core-Linux-x86_64.bin";
        byte[] completeBody = nativeElf();
        byte[] truncatedBody = Arrays.copyOf(completeBody, completeBody.length / 2);
        HttpServer server =
                startNativeDownloadServer(
                        fileName, completeBody.length, completeBody, md5(completeBody));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-existing-truncated")
                            .toFile();
            File pluginCore = new File(pluginsFolder, fileName);
            Files.write(pluginCore.toPath(), truncatedBody);

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(
                            pluginsFolder.getAbsolutePath(), true, "Linux-x86_64");

            assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
            assertArrayEquals(completeBody, Files.readAllBytes(result.toPath()));
            assertEquals(
                    md5(completeBody) + "  " + fileName + "\n",
                    Files.readString(new File(pluginsFolder, fileName + ".md5").toPath()));
            assertTrue(result.canExecute());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldValidateNativeChecksumWhenContentLengthIsMissing() throws Exception {
        String fileName = "plugin-core-Linux-x86_64.bin";
        byte[] body = nativeElf();
        HttpServer server = startNativeDownloadServer(fileName, 0, body, md5(body));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-chunked").toFile();

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(
                            pluginsFolder.getAbsolutePath(), true, "Linux-x86_64");

            assertArrayEquals(body, Files.readAllBytes(result.toPath()));
            assertEquals(
                    md5(body) + "  " + fileName + "\n",
                    Files.readString(new File(pluginsFolder, fileName + ".md5").toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldRejectNativePluginCoreWhenPublishedChecksumDoesNotMatch() throws Exception {
        String fileName = "plugin-core-Linux-x86_64.bin";
        byte[] body = nativeElf();
        HttpServer server =
                startNativeDownloadServer(
                        fileName, body.length, body, "00000000000000000000000000000000");
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-checksum-mismatch")
                            .toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath(), true, "Linux-x86_64"));

            assertTrue(thrown.getMessage().contains("checksum mismatch"));
            assertFalse(new File(pluginsFolder, fileName).exists());
            assertFalse(new File(pluginsFolder, fileName + ".md5").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldNotPublishNativePluginCoreWhenChecksumCannotBePublished() throws Exception {
        String fileName = "plugin-core-Linux-x86_64.bin";
        byte[] body = nativeElf();
        HttpServer server = startNativeDownloadServer(fileName, body.length, body, md5(body));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-checksum-publish").toFile();
            Path checksumPath = new File(pluginsFolder, fileName + ".md5").toPath();
            Files.createDirectory(checksumPath);
            Files.writeString(checksumPath.resolve("keep"), "occupied", StandardCharsets.UTF_8);

            assertThrows(
                    RuntimeException.class,
                    () ->
                            PluginCoreUtils.tryDownloadPluginCoreFile(
                                    pluginsFolder.getAbsolutePath(), true, "Linux-x86_64"));

            assertFalse(new File(pluginsFolder, fileName).exists());
            assertTrue(Files.isDirectory(checksumPath));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldAcceptExistingWindowsPortableExecutable() throws Exception {
        File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-native-windows").toFile();
        File pluginCore = new File(pluginsFolder, "plugin-core-Windows-x86_64.exe");
        byte[] body = nativePortableExecutable();
        Files.write(pluginCore.toPath(), body);

        File result =
                PluginCoreUtils.tryDownloadPluginCoreFile(
                        pluginsFolder.getAbsolutePath(), true, "Windows-x86_64");

        assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
        assertArrayEquals(body, Files.readAllBytes(result.toPath()));
    }

    @Test
    public void shouldAcceptExistingMacMachOExecutable() throws Exception {
        File pluginsFolder = Files.createTempDirectory("zrlog-plugin-core-native-macos").toFile();
        File pluginCore = new File(pluginsFolder, "plugin-core-Darwin-arm64.bin");
        byte[] body = nativeMachO();
        Files.write(pluginCore.toPath(), body);

        File result =
                PluginCoreUtils.tryDownloadPluginCoreFile(
                        pluginsFolder.getAbsolutePath(), true, "Darwin-arm64");

        assertEquals(pluginCore.getCanonicalFile(), result.getCanonicalFile());
        assertArrayEquals(body, Files.readAllBytes(result.toPath()));
        assertTrue(result.canExecute());
    }

    @Test
    public void shouldReplaceNativePluginCoreWhenLocalChecksumDoesNotMatch() throws Exception {
        String fileName = "plugin-core-Linux-x86_64.bin";
        byte[] body = nativeElf();
        HttpServer server = startNativeDownloadServer(fileName, body.length, body, md5(body));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-local-checksum").toFile();
            File pluginCore = new File(pluginsFolder, fileName);
            Files.write(pluginCore.toPath(), body);
            Files.writeString(
                    new File(pluginsFolder, fileName + ".md5").toPath(),
                    "00000000000000000000000000000000  " + fileName + "\n");

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(
                            pluginsFolder.getAbsolutePath(), true, "Linux-x86_64");

            assertArrayEquals(body, Files.readAllBytes(result.toPath()));
            assertEquals(
                    md5(body) + "  " + fileName + "\n",
                    Files.readString(new File(pluginsFolder, fileName + ".md5").toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldReplaceNativeExecutableForWrongTargetPlatform() throws Exception {
        String fileName = "plugin-core-Windows-x86_64.exe";
        byte[] windowsBody = nativePortableExecutable();
        HttpServer server =
                startNativeDownloadServer(
                        fileName, windowsBody.length, windowsBody, md5(windowsBody));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-wrong-platform").toFile();
            File pluginCore = new File(pluginsFolder, fileName);
            Files.write(pluginCore.toPath(), nativeElf());

            File result =
                    PluginCoreUtils.tryDownloadPluginCoreFile(
                            pluginsFolder.getAbsolutePath(), true, "Windows-x86_64");

            assertArrayEquals(windowsBody, Files.readAllBytes(result.toPath()));
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldRejectMachOExecutablePublishedForLinuxTarget() throws Exception {
        String fileName = "plugin-core-Linux-amd64.bin";
        byte[] body = nativeMachO();
        HttpServer server = startNativeDownloadServer(fileName, body.length, body, md5(body));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-wrong-os").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath(), true, "Linux-amd64"));

            assertTrue(thrown.getMessage().contains("target platform"));
            assertFalse(new File(pluginsFolder, fileName).exists());
            assertFalse(new File(pluginsFolder, fileName + ".md5").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldRejectX86ExecutablePublishedForArmTarget() throws Exception {
        String fileName = "plugin-core-Linux-arm64.bin";
        byte[] body = nativeElf();
        HttpServer server = startNativeDownloadServer(fileName, body.length, body, md5(body));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-wrong-arch").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath(), true, "Linux-arm64"));

            assertTrue(thrown.getMessage().contains("architecture does not match"));
            assertFalse(new File(pluginsFolder, fileName).exists());
            assertFalse(new File(pluginsFolder, fileName + ".md5").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldNotPublishTruncatedNativePluginCoreDownload() throws Exception {
        byte[] body = "partial-native".getBytes(StandardCharsets.UTF_8);
        HttpServer server =
                startNativeDownloadServer(
                        "plugin-core-Linux-x86_64.bin", body.length + 20, body, md5(body));
        String previousResourceDownloadUrl =
                setBlogBuildInfoString(
                        "resourceDownloadUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            File pluginsFolder =
                    Files.createTempDirectory("zrlog-plugin-core-native-truncated").toFile();

            RuntimeException thrown =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    PluginCoreUtils.tryDownloadPluginCoreFile(
                                            pluginsFolder.getAbsolutePath(), true, "Linux-x86_64"));

            assertTrue(thrown.getMessage().contains("download plugin core error"));
            assertFalse(new File(pluginsFolder, "plugin-core-Linux-x86_64.bin").exists());
            assertNoPluginCoreDownloadParts(pluginsFolder);
        } finally {
            setBlogBuildInfoString("resourceDownloadUrl", previousResourceDownloadUrl);
            server.stop(0);
        }
    }

    @Test
    public void shouldReturnFallbackValuesWhenWebsiteKvDaoIsUnavailable() {
        WebsiteKvService service =
                new WebsiteKvService(() -> new WebSiteRepository(queryDataSource));

        assertNull(service.getString("missing"));
        assertEquals(
                Collections.emptyMap(), service.getByNames(Collections.singletonList("missing")));
        assertEquals(Collections.emptyList(), service.listByPrefix("missing."));

        UpgradeWebSiteInfo upgrade = service.upgradeWebSiteInfo();
        assertEquals(
                Integer.valueOf(AutoUpgradeVersionType.ONE_DAY.getCycle()),
                upgrade.getAutoUpgradeVersion());
        assertFalse(upgrade.getUpgradePreview());
    }

    @Test
    public void shouldReturnFalseWhenWebsiteKvQuietWriteFails() throws Exception {
        DataSourceWrapper previousDataSource = setQueryDataSource(null);
        try {
            setQueryDataSource(dataSource(new FailingQueryRunner()));
            WebsiteKvService service =
                    new WebsiteKvService(() -> new WebSiteRepository(queryDataSource));

            assertFalse(service.putStringQuietly("missing", "value"));
            assertFalse(service.removeQuietly("missing"));
        } finally {
            restoreQueryDataSource(previousDataSource);
        }
    }

    @Test
    public void shouldExposeCacheUtilsFastFallbacks() throws Exception {
        assertFalse(cacheRefresh(null).refreshStaticSiteCache(null, null));
        assertFalse(cacheRefresh(null).refreshStaticSiteCache(null, Collections.emptyList()));
    }

    @Test
    public void shouldReportNoStaticRefreshWhenTheMatchingModuleIsAbsent() {
        com.zrlog.business.service.CacheRefreshService refresh =
                new com.zrlog.business.service.CacheRefreshService(
                        new FakeCacheService(0L),
                        () -> null,
                        Collections::emptyList,
                        () -> new WebSiteRepository(queryDataSource));
        assertFalse(
                refresh.refreshStaticSiteCache(
                        request("https"), Collections.singletonList(StaticSiteType.BLOG)));
    }

    @Test
    public void cancelledStaticDeliveryStopsItsPoller() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var exited = new java.util.concurrent.CountDownLatch(1);
        var site =
                new FakeStaticSitePlugin() {
                    @Override
                    public boolean isSynchronized(String scheme) {
                        entered.countDown();
                        try {
                            Thread.sleep(8000);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } finally {
                            exited.countDown();
                        }
                        return true;
                    }
                };
        var service =
                new com.zrlog.business.service.CacheRefreshService(
                        new FakeCacheService(0L),
                        () -> null,
                        () -> Collections.singletonList(site),
                        () -> {
                            throw new AssertionError(
                                    "Cancelled delivery cannot update the version");
                        });
        var request = request("https");
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        Thread caller =
                new Thread(
                        () -> {
                            try {
                                service.refreshStaticSiteCache(
                                        request, Collections.singletonList(StaticSiteType.BLOG));
                            } catch (RuntimeException error) {
                                interrupted.set(
                                        Thread.currentThread().isInterrupted()
                                                && error.getCause()
                                                        instanceof InterruptedException);
                            }
                        });
        caller.start();
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            caller.interrupt();
            caller.join(3000);
        }
        assertTrue(interrupted.get());
        assertTrue(exited.await(2, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test
    public void rejectedGenerationCannotReportStaticRefreshSuccess() {
        var site =
                new FakeStaticSitePlugin() {
                    @Override
                    public boolean start() {
                        return false;
                    }

                    @Override
                    public boolean isSynchronized(String scheme) {
                        throw new AssertionError("unexpected sync");
                    }
                };
        var service =
                new com.zrlog.business.service.CacheRefreshService(
                        new FakeCacheService(0L),
                        () -> null,
                        () -> Collections.singletonList(site),
                        () -> new WebSiteRepository(queryDataSource));
        var failure =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                service.refreshStaticSiteCache(
                                        request("https"),
                                        Collections.singletonList(StaticSiteType.BLOG)));
        assertTrue(failure.getCause().getCause() instanceof IllegalStateException);
    }

    @Test
    public void changesDuringDeliveryShareOneFollowUpAndWaitForItsSync() throws Exception {
        var previous = setQueryDataSource(dataSource(new FakeQueryRunner()));
        var checking = List.of(new CountDownLatch(1), new CountDownLatch(1));
        var release = List.of(new CountDownLatch(1), new CountDownLatch(1));
        List<String> notifications = new ArrayList<>();
        FakePluginCorePlugin plugins =
                new FakePluginCorePlugin() {
                    @Override
                    public boolean refreshCache(String version, HttpRequest request) {
                        notifications.add(version);
                        return super.refreshCache(version, request);
                    }
                };
        FakeStaticSitePlugin site =
                new FakeStaticSitePlugin() {
                    int round;

                    @Override
                    public boolean isSynchronized(String scheme) {
                        int current = round++;
                        checking.get(current).countDown();
                        try {
                            return release.get(current).await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                };
        FakeCacheService cache =
                new FakeCacheService(0L, true, "blog.example.com") {
                    long version;

                    @Override
                    public BaseDataInitVO refreshInitData() {
                        var data = super.refreshInitData();
                        data.setVersion(++version);
                        return data;
                    }
                };
        try {
            applicationConfig = new CacheTestConfig(plugins, site, cache);
            var service = cacheRefresh(cache);
            var types = List.of(StaticSiteType.BLOG);
            var first = service.updateCacheAsync(request("https"), types);
            assertTrue(checking.get(0).await(3, TimeUnit.SECONDS));
            List<CompletableFuture<Boolean>> changes = new ArrayList<>();
            for (int i = 0; i < 10; i++)
                changes.add(service.updateCacheAsync(request("https"), types));
            assertEquals(11, cache.refreshInitDataCount);
            assertEquals(1, site.startCount);
            assertEquals(2, plugins.refreshCacheCount);
            assertFalse(first.isDone());
            release.get(0).countDown();
            assertTrue(first.get(3, TimeUnit.SECONDS));
            assertTrue(checking.get(1).await(3, TimeUnit.SECONDS));
            for (var change : changes) assertFalse(change.isDone());
            release.get(1).countDown();
            for (var change : changes) assertTrue(change.get(3, TimeUnit.SECONDS));
            assertEquals(2, site.startCount);
            assertEquals(List.of("1", "static-version", "11", "static-version"), notifications);
        } finally {
            release.forEach(CountDownLatch::countDown);
            restoreQueryDataSource(previous);
        }
    }

    @Test
    public void failedDeliveryNotificationDoesNotPollOrMarkVersionAndCanRetry() throws Exception {
        var previous = setQueryDataSource(dataSource(new FakeQueryRunner()));
        var polls = new AtomicInteger();
        var site =
                new FakeStaticSitePlugin() {
                    @Override
                    public boolean isSynchronized(String scheme) {
                        polls.incrementAndGet();
                        return true;
                    }
                };
        var plugin =
                new FakePluginCorePlugin() {
                    boolean reject = true;

                    @Override
                    public boolean refreshCache(String version, HttpRequest request) {
                        if ("static-version".equals(version) && reject) {
                            reject = false;
                            return false;
                        }
                        return true;
                    }
                };
        try {
            var cache = new FakeCacheService(99L, true, "blog.example.com");
            applicationConfig = new CacheTestConfig(plugin, site, cache);
            var service = cacheRefresh(cache);
            var types = List.of(StaticSiteType.BLOG);
            var failed = service.updateCacheAsync(request("https"), types);
            assertThrows(
                    java.util.concurrent.ExecutionException.class,
                    () -> failed.get(3, TimeUnit.SECONDS));
            assertEquals(0, polls.get());
            assertTrue(service.updateCacheAsync(request("https"), types).get(3, TimeUnit.SECONDS));
            assertEquals(1, polls.get());
        } finally {
            restoreQueryDataSource(previous);
        }
    }

    @Test
    public void shouldRefreshStaticSiteCacheWithPluginCoreNotification() throws Exception {
        DataSourceWrapper previousDataSource = setQueryDataSource(null);
        FakeQueryRunner queryRunner = new FakeQueryRunner();
        FakePluginCorePlugin pluginCorePlugin = new FakePluginCorePlugin();
        FakeStaticSitePlugin staticSitePlugin = new FakeStaticSitePlugin();
        try {
            PathUtil.setRootPath(temporaryFolder.newFolder("zrlog-cache-utils").getAbsolutePath());
            setQueryDataSource(dataSource(queryRunner));
            applicationConfig = new CacheTestConfig(pluginCorePlugin, staticSitePlugin);

            boolean refreshed =
                    cacheRefresh(null)
                            .refreshStaticSiteCache(
                                    request("https"),
                                    Collections.singletonList(StaticSiteType.BLOG));

            assertTrue(refreshed);
            assertEquals(1, staticSitePlugin.startCount);
            assertEquals(1, pluginCorePlugin.startCount);
            assertEquals(1, pluginCorePlugin.refreshCacheCount);
            assertEquals("static-version", pluginCorePlugin.lastCacheVersion);
            assertTrue(queryRunner.sql.startsWith("UPDATE `website` SET `value`=?"));
            assertEquals("static-version", queryRunner.params[0]);
            assertEquals(1L, queryRunner.params[3]);
            assertEquals(9L, queryRunner.params[4]);
            assertTrue(
                    com.hibegin.common.dao.ResultValueConvertUtils.parseDate(queryRunner.params[1])
                            > 0);
        } finally {
            restoreQueryDataSource(previousDataSource);
        }
    }

    @Test
    public void shouldUpdateCacheSynchronouslyAndNotifyPluginCore() throws Exception {
        FakePluginCorePlugin pluginCorePlugin = new FakePluginCorePlugin();
        FakeCacheService cacheService = new FakeCacheService(77L);
        {
            PathUtil.setRootPath(temporaryFolder.newFolder("zrlog-update-cache").getAbsolutePath());
            applicationConfig =
                    new CacheTestConfig(pluginCorePlugin, new FakeStaticSitePlugin(), cacheService);

            com.zrlog.business.service.CacheRefreshService refresh = cacheRefresh(cacheService);
            refresh.updateCache(
                    false, request("http"), Collections.singletonList(StaticSiteType.BLOG));

            assertEquals(1, cacheService.refreshInitDataCount);
            assertEquals(1, pluginCorePlugin.startCount);
            assertEquals(1, pluginCorePlugin.refreshCacheCount);
            assertEquals("77", pluginCorePlugin.lastCacheVersion);
        }
    }

    @Test
    public void shouldUpdateCacheSynchronouslyOrThrowAndNotifyPluginCore() throws Exception {
        FakePluginCorePlugin pluginCorePlugin = new FakePluginCorePlugin();
        FakeCacheService cacheService = new FakeCacheService(78L);
        {
            PathUtil.setRootPath(
                    temporaryFolder.newFolder("zrlog-update-cache-strict").getAbsolutePath());
            applicationConfig =
                    new CacheTestConfig(pluginCorePlugin, new FakeStaticSitePlugin(), cacheService);

            cacheRefresh(cacheService)
                    .updateCacheSynchronouslyOrThrow(
                            request("http"), Collections.singletonList(StaticSiteType.BLOG));

            assertEquals(1, cacheService.refreshInitDataCount);
            assertEquals(1, pluginCorePlugin.startCount);
            assertEquals(1, pluginCorePlugin.refreshCacheCount);
            assertEquals("78", pluginCorePlugin.lastCacheVersion);
        }
    }

    @Test
    public void shouldSwallowCacheRefreshFailureDuringUpdateCache() throws Exception {
        CacheService cacheService = new ThrowingCacheService();
        applicationConfig =
                new CacheTestConfig(
                        new FakePluginCorePlugin(), new FakeStaticSitePlugin(), cacheService);

        com.zrlog.business.service.CacheRefreshService refresh = cacheRefresh(cacheService);
        refresh.updateCache(false, request("http"), Collections.singletonList(StaticSiteType.BLOG));
    }

    @Test
    public void shouldPropagateCacheRefreshFailureDuringSynchronousStrictUpdate() throws Exception {
        CacheService cacheService = new ThrowingCacheService();
        applicationConfig =
                new CacheTestConfig(
                        new FakePluginCorePlugin(), new FakeStaticSitePlugin(), cacheService);

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                cacheRefresh(cacheService)
                                        .updateCacheSynchronouslyOrThrow(
                                                request("http"),
                                                Collections.singletonList(StaticSiteType.BLOG)));

        assertEquals("refresh failed", error.getMessage());
    }

    @Test
    public void shouldContinueStaticSiteRefreshWhenVersionWriteFails() throws Exception {
        DataSourceWrapper previousDataSource = setQueryDataSource(null);
        FakePluginCorePlugin pluginCorePlugin = new FakePluginCorePlugin();
        FakeStaticSitePlugin staticSitePlugin = new FakeStaticSitePlugin();
        try {
            setQueryDataSource(dataSource(new FailingQueryRunner()));
            applicationConfig = new CacheTestConfig(pluginCorePlugin, staticSitePlugin);

            boolean refreshed =
                    cacheRefresh(null)
                            .refreshStaticSiteCache(
                                    request("https"),
                                    Collections.singletonList(StaticSiteType.BLOG));

            assertTrue(refreshed);
            assertEquals(1, staticSitePlugin.startCount);
            assertEquals(1, pluginCorePlugin.refreshCacheCount);
        } finally {
            restoreQueryDataSource(previousDataSource);
        }
    }

    @Test
    public void shouldUpdateCacheAndRefreshStaticSiteWhenStaticHtmlIsEnabled() throws Exception {
        DataSourceWrapper previousDataSource = setQueryDataSource(null);
        FakePluginCorePlugin pluginCorePlugin = new FakePluginCorePlugin();
        FakeStaticSitePlugin staticSitePlugin = new FakeStaticSitePlugin();
        FakeCacheService cacheService = new FakeCacheService(99L, true, "blog.example.com");
        try {
            setQueryDataSource(dataSource(new FakeQueryRunner()));
            applicationConfig =
                    new CacheTestConfig(pluginCorePlugin, staticSitePlugin, cacheService);

            cacheRefresh(cacheService)
                    .updateCache(
                            false,
                            request("https"),
                            Collections.singletonList(StaticSiteType.BLOG));

            assertEquals(1, cacheService.refreshInitDataCount);
            assertEquals(1, staticSitePlugin.startCount);
            assertEquals(2, pluginCorePlugin.refreshCacheCount);
            assertEquals("static-version", pluginCorePlugin.lastCacheVersion);
        } finally {
            restoreQueryDataSource(previousDataSource);
        }
    }

    @Test
    public void shouldUpdateCacheAsynchronouslyAndNotifyPluginCore() throws Exception {
        FakePluginCorePlugin pluginCorePlugin = new FakePluginCorePlugin();
        FakeCacheService cacheService = new FakeCacheService(88L);
        {
            applicationConfig =
                    new CacheTestConfig(pluginCorePlugin, new FakeStaticSitePlugin(), cacheService);

            com.zrlog.business.service.CacheRefreshService refresh = cacheRefresh(cacheService);
            refresh.updateCache(
                    true, request("http"), Collections.singletonList(StaticSiteType.BLOG));
            waitUntil(() -> pluginCorePlugin.refreshCacheCount == 1);

            assertEquals(1, cacheService.refreshInitDataCount);
            assertEquals(1, pluginCorePlugin.startCount);
            assertEquals("88", pluginCorePlugin.lastCacheVersion);
        }
    }

    private com.zrlog.business.service.CacheRefreshService cacheRefresh(CacheService cache) {
        ZrLogConfig config = applicationConfig;
        return new com.zrlog.business.service.CacheRefreshService(
                cache == null ? new FakeCacheService(0L) : cache,
                () -> config == null ? null : config.getPlugin(PluginCorePlugin.class),
                () ->
                        config == null
                                ? Collections.emptyList()
                                : config.getPluginsByClazz(StaticSitePlugin.class),
                () -> new WebSiteRepository(queryDataSource));
    }

    private DataSourceWrapper setQueryDataSource(DataSourceWrapper dataSource) {
        DataSourceWrapper previous = queryDataSource;
        queryDataSource = dataSource;
        return previous;
    }

    private void restoreQueryDataSource(DataSourceWrapper previousDataSource) {
        queryDataSource = previousDataSource;
    }

    private static class CacheTestConfig extends ZrLogConfig {
        private final FakePluginCorePlugin pluginCorePlugin;
        private final FakeStaticSitePlugin staticSitePlugin;
        private final CacheService cacheService;

        CacheTestConfig(
                FakePluginCorePlugin pluginCorePlugin, FakeStaticSitePlugin staticSitePlugin) {
            this(pluginCorePlugin, staticSitePlugin, null);
        }

        CacheTestConfig(
                FakePluginCorePlugin pluginCorePlugin,
                FakeStaticSitePlugin staticSitePlugin,
                CacheService cacheService) {
            super(18080, null, "");
            this.pluginCorePlugin = pluginCorePlugin;
            this.staticSitePlugin = staticSitePlugin;
            this.cacheService = cacheService;
        }

        @Override
        public boolean isInstalled() {
            return false;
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
        public <T> T getWebSetup(Class<T> capability) {
            if (capability == WebSiteInfoProvider.class) {
                CacheService cache = cacheForTest();
                return cache == null
                        ? null
                        : capability.cast((WebSiteInfoProvider) cache::getPublicWebSiteInfo);
            }
            return super.getWebSetup(capability);
        }

        private CacheService cacheForTest() {
            return cacheService;
        }

        @Override
        public <T extends IPlugin> T getPlugin(Class<T> pluginClass) {
            if (pluginClass.isInstance(pluginCorePlugin)) {
                return pluginClass.cast(pluginCorePlugin);
            }
            return null;
        }

        @Override
        public <T extends IPlugin> List<T> getPluginsByClazz(Class<T> pluginClass) {
            if (pluginClass.isInstance(staticSitePlugin)) {
                return Collections.singletonList(pluginClass.cast(staticSitePlugin));
            }
            return Collections.emptyList();
        }
    }

    private static class FakeQueryRunner extends QueryRunner {
        private String sql;
        private Object[] params = new Object[0];

        @Override
        public int update(String sql, Object... params) {
            this.sql = sql;
            this.params = Arrays.copyOf(params, params.length);
            return 1;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T query(String sql, ResultSetHandler<T> rsh, Object... params) {
            this.sql = sql;
            this.params = Arrays.copyOf(params, params.length);
            if (rsh instanceof org.apache.commons.dbutils.handlers.MapListHandler) {
                Map<String, Object> row = new HashMap<>();
                row.put("siteId", 1L);
                row.put("version", 9L);
                row.put("createdAt", null);
                row.put("updatedAt", null);
                row.put("name", params[0]);
                row.put("value", "previous");
                row.put("remark", null);
                return (T) List.of(row);
            }
            return (T) Integer.valueOf(1);
        }
    }

    private static class FailingQueryRunner extends QueryRunner {
        @Override
        public int update(String sql, Object... params) throws SQLException {
            throw new SQLException("write failed");
        }

        @Override
        public <T> T query(String sql, ResultSetHandler<T> rsh, Object... params)
                throws SQLException {
            throw new SQLException("read failed");
        }
    }

    private static class FakePluginCorePlugin implements PluginCorePlugin {
        private boolean started;
        private int startCount;
        private int refreshCacheCount;
        private String lastCacheVersion;

        @Override
        public boolean refreshCache(String cacheVersion, HttpRequest request) {
            refreshCacheCount++;
            lastCacheVersion = cacheVersion;
            return true;
        }

        @Override
        public boolean start() {
            startCount++;
            started = true;
            return true;
        }

        @Override
        public boolean isStarted() {
            return started;
        }

        @Override
        public boolean stop() {
            started = false;
            return true;
        }

        @Override
        public CloseResponseHandle getContext(
                String uri, HttpMethod method, HttpRequest request, AdminTokenVO adminTokenVO)
                throws IOException, URISyntaxException, InterruptedException {
            return null;
        }

        @Override
        public <T> T requestService(
                HttpRequest inputRequest,
                Map<String, String[]> params,
                AdminTokenVO adminTokenVO,
                Class<T> clazz)
                throws IOException, URISyntaxException, InterruptedException {
            return null;
        }

        @Override
        public boolean accessPlugin(
                String uri, HttpRequest request, HttpResponse response, AdminTokenVO adminTokenVO)
                throws IOException, URISyntaxException, InterruptedException {
            return false;
        }

        @Override
        public String getToken() {
            return "token";
        }
    }

    private static class FakeStaticSitePlugin implements StaticSitePlugin {
        private final com.zrlog.common.vo.PublicWebSiteInfo site =
                new com.zrlog.common.vo.PublicWebSiteInfo();
        private final Lock lock = new ReentrantLock();
        private int startCount;

        @Override
        public com.zrlog.common.vo.PublicWebSiteInfo getSiteInfo() {
            return site;
        }

        @Override
        public String getSiteVersion() {
            return "static-version";
        }

        @Override
        public boolean isSynchronized(String scheme) {
            return "https".equals(scheme);
        }

        @Override
        public String getVersionFileName() {
            return "version.txt";
        }

        @Override
        public String getDbCacheKey() {
            return "test.static.version";
        }

        @Override
        public String getContextPath() {
            return "";
        }

        @Override
        public String getDefaultLang() {
            return "zh_CN";
        }

        @Override
        public Map<String, HandleState> getHandleStatusPageMap() {
            return Collections.emptyMap();
        }

        @Override
        public Lock getParseLock() {
            return lock;
        }

        @Override
        public Executor getExecutorService() {
            return Runnable::run;
        }

        @Override
        public List<File> getCacheFiles() {
            return Collections.emptyList();
        }

        @Override
        public StaticSiteType getType() {
            return StaticSiteType.BLOG;
        }

        @Override
        public boolean start() {
            startCount++;
            return true;
        }

        @Override
        public boolean isStarted() {
            return true;
        }

        @Override
        public boolean stop() {
            return true;
        }

        @Override
        public File loadCacheFile(HttpRequest request) {
            return null;
        }
    }

    private static class FakeCacheService implements CacheService {
        private final Long version;
        private final boolean generatorHtmlStatus;
        private final String host;
        private int refreshInitDataCount;

        FakeCacheService(Long version) {
            this(version, false, "");
        }

        FakeCacheService(Long version, boolean generatorHtmlStatus, String host) {
            this.version = version;
            this.generatorHtmlStatus = generatorHtmlStatus;
            this.host = host;
        }

        @Override
        public long getWebSiteVersion() {
            return version;
        }

        @Override
        public BaseDataInitVO getInitData() {
            return refreshInitData();
        }

        @Override
        public BaseDataInitVO refreshInitData() {
            refreshInitDataCount++;
            BaseDataInitVO initVO = new BaseDataInitVO();
            initVO.setVersion(version);
            return initVO;
        }

        @Override
        public PublicWebSiteInfo getPublicWebSiteInfo() {
            PublicWebSiteInfo publicWebSiteInfo = new PublicWebSiteInfo();
            publicWebSiteInfo.setGenerator_html_status(generatorHtmlStatus);
            publicWebSiteInfo.setHost(host);
            return publicWebSiteInfo;
        }

        @Override
        public List<TypeDTO> getArticleTypes() {
            return Collections.emptyList();
        }

        @Override
        public List<TagDTO> getTags() {
            return Collections.emptyList();
        }

        @Override
        public UserBasicDTO getUserInfoById(Long userId) {
            return null;
        }

        @Override
        public Map<String, Object> getTemplateConfigMapWithCache(String template) {
            return Collections.emptyMap();
        }
    }

    private static class ThrowingCacheService extends FakeCacheService {
        ThrowingCacheService() {
            super(0L);
        }

        @Override
        public BaseDataInitVO refreshInitData() {
            throw new IllegalStateException("refresh failed");
        }
    }
}

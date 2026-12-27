package com.zrlog.blog.web.plugin;

import static org.junit.Assert.*;

import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpResponse;
import com.hibegin.http.server.api.Interceptor;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.util.PathUtil;
import com.zrlog.business.plugin.StaticGenerationBudget;
import com.zrlog.business.plugin.StaticRenderContext;
import com.zrlog.business.plugin.StaticSitePlugin;
import com.zrlog.business.plugin.StaticSiteRenderer;
import com.zrlog.common.vo.PublicWebSiteInfo;
import com.zrlog.data.dto.FaviconBase64DTO;
import com.zrlog.util.ExecutionDeadline;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BlogPageStaticSitePluginTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static HttpRequest request(String uri) {
        var attributes = new HashMap<String, Object>();
        return (HttpRequest)
                Proxy.newProxyInstance(
                        HttpRequest.class.getClassLoader(),
                        new Class<?>[] {HttpRequest.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("getUri")) return uri;
                            if (method.getName().equals("getAttr")) return attributes;
                            return null;
                        });
    }

    @Test
    public void withdrawalRetiresBatchAndRequestPagesWithoutTouchingAssets() throws Exception {
        for (boolean bounded : new boolean[] {true, false}) {
            withPlugin(
                    bounded,
                    (plugin, site) -> {
                        assertTrue(bounded ? plugin.startWithinBudget(budget()) : plugin.start());
                        var home = plugin.getCacheFile("/index.html").toPath();
                        var article = plugin.getCacheFile("/article.html").toPath();
                        var extra = plugin.getCacheFile("/sort/other.html").toPath();
                        var old = Files.readAllBytes(article);
                        assertArrayEquals(old, plugin.readPublicPage(request("/article.html")));
                        assertArrayEquals(
                                Files.readAllBytes(home), plugin.readPublicPage(request("/")));
                        HttpRequest list = request("/sort/other.html");
                        assertNull(plugin.readPublicPage(list));
                        plugin.cachePublicPage(list, "related");
                        assertEquals("related", Files.readString(extra));
                        assertArrayEquals(
                                "related".getBytes(StandardCharsets.UTF_8),
                                plugin.readPublicPage(list));
                        HttpRequest slow = request("/late.html");
                        assertNull(plugin.readPublicPage(slow));
                        plugin.invalidatePublicPages();
                        assertFalse(Files.exists(home));
                        assertFalse(Files.exists(article));
                        assertFalse(Files.exists(extra));
                        assertTrue(
                                plugin.getCacheFile("/include/templates/fixture/css/main.css")
                                        .exists());
                        assertTrue(plugin.getCacheFile("/version.txt").exists());
                        plugin.cachePublicPage(slow, "retired");
                        assertFalse(plugin.getCacheFile("/late.html").exists());
                        Files.write(article, old);
                        assertNull(
                                plugin.readPublicPage(request("/article.html"), () -> "withdrawn"));
                        assertNull(plugin.readPublicPage(request("/article.html"), () -> null));
                    });
        }
    }

    @Test
    public void aNewBatchRejectsLateWritersAndChangedFilesEvenAtTheSameRevision() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    HttpRequest slow = request("/article.html");
                    assertNull(plugin.readPublicPage(slow));
                    plugin.cachePublicPage(slow, "first");
                    assertTrue(plugin.startWithinBudget(budget()));
                    var article = plugin.getCacheFile("/article.html").toPath();
                    var expected = Files.readAllBytes(article);
                    plugin.cachePublicPage(slow, "first");
                    assertArrayEquals(expected, Files.readAllBytes(article));
                    Files.write(article, new byte[expected.length]);
                    assertNull(plugin.readPublicPage(request("/article.html")));
                    Files.writeString(article, "truncated");
                    assertNull(plugin.readPublicPage(request("/article.html")));
                    assertNotNull(plugin.readPublicPage(request("/")));
                    assertNull(plugin.readPublicPage(request("/"), () -> "other-instance"));
                    assertFalse(Files.exists(article));
                    assertFalse(plugin.getCacheFile("/index.html").exists());
                });
    }

    @Test
    public void staleRevisionCheckCannotRetireNewlyPublishedPages() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    HttpRequest late = request("/article.html");
                    assertNull(
                            plugin.readPublicPage(
                                    late,
                                    () -> {
                                        plugin.invalidatePublicPages();
                                        HttpRequest fresh = request("/article.html");
                                        assertNull(plugin.readPublicPage(fresh, () -> "current"));
                                        plugin.cachePublicPage(fresh, "current article");
                                        return "old";
                                    }));
                    plugin.cachePublicPage(late, "outdated article");
                    assertArrayEquals(
                            "current article".getBytes(StandardCharsets.UTF_8),
                            plugin.readPublicPage(request("/article.html"), () -> "current"));
                });
    }

    @Test
    public void failedRemovalDisablesReadsAndIsRetriedOnTheNextRefresh() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    var request = request("/extra.html");
                    assertNull(plugin.readPublicPage(request));
                    plugin.cachePublicPage(request, "old");
                    Path page = plugin.getCacheFile("/extra.html").toPath();
                    Files.delete(page);
                    Files.createDirectory(page);
                    Path kept = Files.writeString(page.resolve("busy"), "busy");
                    plugin.invalidatePublicPages();
                    Files.delete(kept);
                    Files.delete(page);
                    Files.writeString(page, "old");
                    assertNull(plugin.readPublicPage(request("/extra.html"), () -> null));
                    assertTrue(plugin.startWithinBudget(budget()));
                    assertFalse(Files.exists(page));
                });
    }

    @Test
    public void withdrawalWhileRenderingPreventsInstallation() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    var fence =
                            new StaticGenerationBudget(
                                    ExecutionDeadline.afterMillis(5000),
                                    () -> {
                                        if (!plugin.getHandleStatusPageMap().isEmpty())
                                            plugin.invalidatePublicPages();
                                    });
                    assertThrows(java.io.IOException.class, () -> plugin.startWithinBudget(fence));
                    assertFalse(plugin.getCacheFile("/index.html").exists());
                    assertFalse(plugin.getCacheFile("/version.txt").exists());
                    assertTrue(plugin.startWithinBudget(budget()));
                });
    }

    @Test
    public void interruptedStartPreservesPublishedFilesAndNextExportGetsFreshContext()
            throws Exception {
        withPlugin(
                (plugin, site) -> {
                    assertTrue(plugin.startWithinBudget(budget()));
                    assertTrue(
                            Files.readString(plugin.getCacheFile("/article.html").toPath())
                                    .contains("</a>2"));
                    String previous = plugin.deliveryVersion();
                    var files = java.util.List.copyOf(plugin.getCacheFiles());
                    assertFalse(files.isEmpty());
                    Thread.currentThread().interrupt();
                    try {
                        assertThrows(CancellationException.class, plugin::start);
                        assertTrue(Thread.currentThread().isInterrupted());
                    } finally {
                        Thread.interrupted();
                    }
                    assertEquals(files, plugin.getCacheFiles());
                    assertEquals(
                            "icon", Files.readString(plugin.getCacheFile("/favicon.ico").toPath()));
                    plugin.getCacheFiles().clear();
                    assertEquals(previous, plugin.deliveryVersion());
                    assertEquals(previous, plugin.deliveryVersionWithinBudget(budget()));
                    site.setRobotRuleContent("Disallow: /private");
                    assertTrue(plugin.startWithinBudget(budget()));
                    assertTrue(
                            Files.readString(plugin.getCacheFile("/article.html").toPath())
                                    .contains("</a>2"));
                    assertNotEquals(previous, plugin.deliveryVersion());
                    assertEquals(plugin.getSiteVersion(), plugin.deliveryVersion());
                    assertEquals(
                            "icon", Files.readString(plugin.getCacheFile("/favicon.ico").toPath()));
                });
    }

    @Test
    public void boundedGenerationCopiesTemplateAndRendersPagesBeforeVersion() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    assertTrue(plugin.startWithinBudget(budget()));
                    assertEquals(
                            "body{}",
                            Files.readString(
                                    plugin.getCacheFile("/include/templates/fixture/css/main.css")
                                            .toPath()));
                    assertEquals(
                            "icon", Files.readString(plugin.getCacheFile("/favicon.ico").toPath()));
                    assertEquals(
                            site.getRobotRuleContent(),
                            Files.readString(plugin.getCacheFile("/robots.txt").toPath()));
                    assertEquals(
                            "/* /error/404.html 404",
                            Files.readString(plugin.getCacheFile("/_redirects").toPath()));
                    assertTrue(plugin.getCacheFile("/index.html").isFile());
                    assertTrue(plugin.getCacheFile("/article.html").isFile());
                    assertTrue(plugin.getCacheFile("/error/404.html").isFile());
                    assertTrue(
                            plugin.getHandleStatusPageMap().values().stream()
                                    .allMatch(
                                            state ->
                                                    state == StaticSitePlugin.HandleState.HANDLED));
                    assertEquals(
                            plugin.getSiteVersion(),
                            Files.readString(
                                    plugin.getCacheFile(plugin.getVersionFileName()).toPath()));
                    assertFalse(plugin.isStarted());
                });
    }

    @Test
    public void missingTemplateCannotPublishSuccessfulVersion() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    site.setTemplate("/include/templates/missing");
                    assertThrows(
                            IllegalStateException.class, () -> plugin.startWithinBudget(budget()));
                    assertFalse(plugin.getCacheFile(plugin.getVersionFileName()).exists());
                    assertFalse(plugin.isStarted());
                });
    }

    @Test
    public void revokedGenerationReleasesItsLockAndDoesNotRenderPages() throws Exception {
        withPlugin(
                (plugin, site) -> {
                    StaticGenerationBudget budget =
                            new StaticGenerationBudget(
                                    ExecutionDeadline.afterMillis(5000),
                                    () -> {
                                        if (!plugin.getCacheFiles().isEmpty())
                                            throw new IllegalStateException("revoked");
                                    });
                    assertThrows(
                            IllegalStateException.class, () -> plugin.startWithinBudget(budget));
                    assertFalse(plugin.getCacheFile("/index.html").exists());
                    assertFalse(plugin.getCacheFile(plugin.getVersionFileName()).exists());
                    assertFalse(plugin.isStarted());
                });
    }

    private StaticGenerationBudget budget() {
        return new StaticGenerationBudget(ExecutionDeadline.afterMillis(5000), () -> {});
    }

    @Test
    public void pageWorkersFollowTheActiveThemeAcrossExports() throws Exception {
        withPlugin(
                false,
                (plugin, site) -> {
                    String standard = site.getTemplate();
                    String hexo = "/include/templates/another";
                    Path root = PathUtil.getStaticFile(hexo).toPath();
                    Files.createDirectories(root.resolve("source"));
                    Files.writeString(root.resolve("package.json"), "{\"name\":\"another\"}");

                    ThreadPoolExecutor workers = (ThreadPoolExecutor) plugin.getExecutorService();
                    assertExportWorkers(plugin, workers, 20);
                    site.setTemplate(hexo);
                    assertExportWorkers(plugin, workers, 4);
                    site.setTemplate(standard);
                    assertExportWorkers(plugin, workers, 20);
                    site.setTemplate("/include/templates/missing");
                    assertExportWorkers(plugin, workers, 4);
                    assertTrue(plugin.stop());
                    assertTrue(workers.awaitTermination(2, TimeUnit.SECONDS));
                });
    }

    private static void assertExportWorkers(
            BlogPageStaticSitePlugin plugin, ThreadPoolExecutor workers, int expected) {
        assertTrue(plugin.start());
        assertSame(workers, plugin.getExecutorService());
        assertEquals(expected, workers.getCorePoolSize());
        assertEquals(expected, workers.getMaximumPoolSize());
        assertTrue(plugin.getCacheFile("/article.html").isFile());
    }

    @Test
    public void stopReleasesThePageWorkersAndDrainsAcceptedWork() throws Exception {
        withPlugin(
                false,
                (plugin, site) -> {
                    ExecutorService workers = (ExecutorService) plugin.getExecutorService();
                    var result = workers.submit(() -> "rendered");
                    assertTrue(plugin.stop());
                    assertTrue(plugin.stop());
                    assertTrue(workers.isShutdown());
                    assertEquals("rendered", result.get(2, TimeUnit.SECONDS));
                    assertTrue(workers.awaitTermination(2, TimeUnit.SECONDS));
                });
    }

    private void withPlugin(Scenario scenario) throws Exception {
        withPlugin(true, scenario);
    }

    private void withPlugin(boolean bounded, Scenario scenario) throws Exception {
        String previous = System.getProperty("sws.root.path");
        BlogPageStaticSitePlugin plugin = null;
        try {
            System.setProperty("sws.root.path", folder.getRoot().getAbsolutePath());
            Path template = PathUtil.getStaticFile("/include/templates/fixture").toPath();
            Files.createDirectories(template.resolve("css"));
            Files.writeString(
                    template.resolve("template.properties"),
                    "name=fixture\ndigest=fixture\nstaticResource=css\n");
            Files.writeString(template.resolve("css/main.css"), "body{}");
            PublicWebSiteInfo site = new PublicWebSiteInfo();
            site.setGenerator_html_status(true);
            site.setHost("blog.example.com");
            site.setTemplate("/include/templates/fixture");
            site.setRobotRuleContent("User-agent: *\nAllow: /");
            FaviconBase64DTO favicon = new FaviconBase64DTO();
            favicon.setGenerator_html_status("true");
            favicon.setFavicon_ico_base64(
                    Base64.getEncoder().encodeToString("icon".getBytes(StandardCharsets.UTF_8)));
            ServerConfig server = new ServerConfig();
            server.setPort(18080);
            server.setContextPath("");
            server.addInterceptor(bounded ? Pages.class : UnboundedPages.class);
            ApplicationContext context = new ApplicationContext(server);
            context.init();
            plugin =
                    new BlogPageStaticSitePlugin(
                            new StaticSiteRenderer(
                                    new RequestConfig(), new ResponseConfig(), context),
                            () -> site,
                            "",
                            () -> favicon);
            // Any accidental use of the legacy worker pool now rejects immediately.
            if (bounded) ((ExecutorService) plugin.getExecutorService()).shutdownNow();
            scenario.run(plugin, site);
        } finally {
            if (plugin != null) ((ExecutorService) plugin.getExecutorService()).shutdownNow();
            if (previous == null) System.clearProperty("sws.root.path");
            else System.setProperty("sws.root.path", previous);
        }
    }

    private interface Scenario {
        void run(BlogPageStaticSitePlugin plugin, PublicWebSiteInfo site) throws Exception;
    }

    public static class UnboundedPages implements Interceptor {
        @Override
        public boolean doInterceptor(HttpRequest request, HttpResponse response) {
            return render(request, response);
        }
    }

    public static class Pages implements Interceptor {
        @Override
        public boolean doInterceptor(HttpRequest request, HttpResponse response) {
            Object value = request.getAttr().get(StaticGenerationBudget.REQUEST_ATTRIBUTE);
            if (!(value instanceof StaticGenerationBudget))
                throw new IllegalStateException("Static generation lost its budget");
            ((StaticGenerationBudget) value).check();
            return render(request, response);
        }
    }

    private static boolean render(HttpRequest request, HttpResponse response) {
        var context = StaticRenderContext.from(request);
        var pages = context.resource(AtomicInteger.class, AtomicInteger::new);
        if (request.getUri().equals("/error/404.html"))
            response.write(
                    new ByteArrayInputStream("missing".getBytes(StandardCharsets.UTF_8)), 404);
        else
            response.renderHtmlStr(
                    "<a href=\"/article.html\">article</a>" + pages.incrementAndGet());
        return false;
    }
}

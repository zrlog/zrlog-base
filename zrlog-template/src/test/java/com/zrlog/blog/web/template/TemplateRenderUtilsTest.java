package com.zrlog.blog.web.template;

import static org.junit.Assert.*;

import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.util.PathUtil;
import com.zrlog.blog.web.util.WebTools;
import com.zrlog.business.service.TemplateInfoHelper;
import com.zrlog.business.template.HtmlTemplateProcessor;
import com.zrlog.business.template.util.TemplateDownloadUtils;
import com.zrlog.common.CacheService;
import com.zrlog.common.Constants;
import com.zrlog.common.cache.dto.LogNavDTO;
import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.common.exception.ArgsException;
import com.zrlog.data.dto.ArticleDetailDTO;
import com.zrlog.util.I18nUtil;
import com.zrlog.util.StaticFileCacheUtils;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TemplateRenderUtilsTest {

    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static HttpRequest request(String contextPath, String host, String uri) {
        return (HttpRequest)
                Proxy.newProxyInstance(
                        TemplateRenderUtilsTest.class.getClassLoader(),
                        new Class[] {HttpRequest.class},
                        (proxy, method, args) -> {
                            if ("getContextPath".equals(method.getName())) {
                                return contextPath;
                            }
                            if ("getHeader".equals(method.getName()) && "Host".equals(args[0])) {
                                return host;
                            }
                            if ("getCreateTime".equals(method.getName()))
                                return System.currentTimeMillis();
                            if ("getAttr".equals(method.getName())) {
                                return Map.of();
                            }
                            if ("getUri".equals(method.getName())) {
                                return uri;
                            }
                            if ("toString".equals(method.getName())) {
                                return "HttpRequestProxy";
                            }
                            return null;
                        });
    }

    private static void archive(String template, String key) throws Exception {
        Path zip = PathUtil.getStaticFile(template + ".zip").toPath();
        Files.createDirectories(zip.getParent());
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var entry :
                    Map.of(
                                    "template.properties", "name=Archived\ndigest=Fixture\n",
                                    "index.ftl", "Home",
                                    "detail.ftl", "Article",
                                    "language/i18n_zh_CN.properties", key + "=FromZip\n",
                                    "style.css", "body{}")
                            .entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
    }

    @Test
    public void previewOnlyInstallsAValidLocalArchiveAndPreservesUnrelatedFiles() throws Exception {
        String previous = System.getProperty("sws.root.path");
        String theme = "/include/templates/queued";
        try {
            System.setProperty("sws.root.path", folder.getRoot().getAbsolutePath());
            Path target = PathUtil.getStaticFile(theme).toPath();
            for (String unavailable : List.of(theme, theme + "/nested", "/other/path", "")) {
                assertThrows(
                        ArgsException.class,
                        () -> TemplateDownloadUtils.preparePreviewTemplate(unavailable));
            }
            assertFalse(Files.exists(target));
            Files.createDirectories(target.getParent());
            Files.writeString(Path.of(target + ".zip"), "broken");
            assertThrows(
                    ArgsException.class, () -> TemplateDownloadUtils.preparePreviewTemplate(theme));
            try (var files = Files.list(target.getParent())) {
                assertEquals(1, files.count());
            }
            archive(theme, "fixtureRetry");
            Files.createDirectory(target);
            Path local = Files.writeString(target.resolve("detail.ftl"), "Customized");
            assertThrows(
                    ArgsException.class, () -> TemplateDownloadUtils.preparePreviewTemplate(theme));
            assertEquals("Customized", Files.readString(local));
            Files.delete(local);
            TemplateDownloadUtils.preparePreviewTemplate(theme);
            assertEquals("Article", Files.readString(local));
        } finally {
            if (previous == null) System.clearProperty("sws.root.path");
            else System.setProperty("sws.root.path", previous);
            StaticFileCacheUtils.getInstance().refreshCacheFileMap();
        }
    }

    @Test
    public void coldPreviewsExtractOnlyTheRequestedThemeBeforeLoadingItsMessages()
            throws Exception {
        String previous = System.getProperty("sws.root.path");
        String active = "/include/templates/template-kernel";
        String selected = "/include/templates/other-theme";
        try {
            System.setProperty("sws.root.path", folder.getRoot().getAbsolutePath());
            archive(active, "fixtureArticleMessage");
            archive(selected, "fixtureHomeMessage");
            var init = new BaseDataInitVO();
            init.getWebSite().setTemplate(active);
            init.getWebSite().setLanguage("zh_CN");
            var cache = cacheFor(init);
            var articleRequest = request("", "example.com", "/api/admin/article/preview");
            var article =
                    TemplateRenderUtils.previewInfo(articleRequest, cache, new ArticleDetailDTO());
            assertEquals("FromZip", article.get_res().get("fixtureArticleMessage"));
            assertEquals(active, article.getTemplate());
            assertEquals("Archived", TemplateInfoHelper.loadTemplateVO(active).getName());
            assertTrue(
                    StaticFileCacheUtils.getInstance().isCacheableByRequest(active + "/style.css"));
            assertFalse(PathUtil.getStaticFile(selected).exists());

            Path detail = PathUtil.getStaticFile(active + "/detail.ftl").toPath();
            Files.writeString(detail, "Customized");
            TemplateRenderUtils.previewInfo(articleRequest, cache, new ArticleDetailDTO());
            assertEquals("Customized", Files.readString(detail));

            var home =
                    TemplateRenderUtils.homePreviewInfo(
                            request("", "example.com", "/api/admin/template/previewConfig"),
                            cache,
                            selected,
                            null,
                            Map.of("accent", "blue"));
            assertEquals("FromZip", home.get_res().get("fixtureHomeMessage"));
            assertEquals("blue", home.get_res().get("accent"));
            assertEquals(selected, home.getTemplate());
            assertEquals(
                    "Home",
                    Files.readString(PathUtil.getStaticFile(selected + "/index.ftl").toPath()));
            assertEquals(active, init.getWebSite().getTemplate());
        } finally {
            I18nUtil.removeI18n();
            var messages = I18nUtil.getI18nVOCache().getBlog().get("zh_CN");
            messages.remove("fixtureArticleMessage");
            messages.remove("fixtureHomeMessage");
            if (previous == null) System.clearProperty("sws.root.path");
            else System.setProperty("sws.root.path", previous);
            StaticFileCacheUtils.getInstance().refreshCacheFileMap();
        }
    }

    @Test
    public void previewsUseLocalThemeAssetsWithoutChangingThePublicCdn() throws Exception {
        String previous = System.getProperty("sws.root.path");
        String template = "/include/templates/preview-fixture";
        try {
            System.setProperty("sws.root.path", folder.getRoot().getAbsolutePath());
            var directory = PathUtil.getStaticFile(template).toPath();
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("style.css"), "body{}");
            Files.writeString(
                    directory.resolve("template.properties"),
                    "name=fixture\ndigest=fixture\nstaticResource=css,js\n");
            var init = new BaseDataInitVO();
            init.getWebSite().setTemplate(template);
            init.getWebSite().setStaticResourceHost("cdn.example.com");
            var cache = cacheFor(init);
            for (String context : List.of("", "/blog")) {
                var article =
                        TemplateRenderUtils.previewInfo(
                                request(context, "example.com", "/api/admin/article/preview"),
                                cache,
                                new ArticleDetailDTO());
                var home =
                        TemplateRenderUtils.homePreviewInfo(
                                request(
                                        context,
                                        "example.com",
                                        "/api/admin/template/previewConfig"),
                                cache,
                                template,
                                null,
                                Map.of());
                for (var preview : List.of(article, home)) {
                    assertEquals(context + template, preview.getUrl());
                    assertEquals(context + template, preview.getTemplateUrl());
                    assertNull(preview.getStaticResourceBaseUrl());
                    assertFalse(preview.getStaticBlog());
                }
                assertEquals("cdn.example.com", init.getWebSite().getStaticResourceHost());
                var request = request(context, "example.com", "/");
                var page = TemplateRenderUtils.fullTemplateInfo(request, cache, null);
                String origin = "0".equals(System.getenv("CDN")) ? "" : "//cdn.example.com";
                String assets = origin + context + template;
                assertEquals(assets, page.getUrl());
                assertEquals(assets, page.getTemplateUrl());
                var processor =
                        new HtmlTemplateProcessor(
                                request,
                                null,
                                Objects.requireNonNullElse(page.getStaticResourceBaseUrl(), "/"),
                                null);
                String html =
                        processor.transform(
                                "<link rel='stylesheet' href='" + assets + "/style.css'>");
                assertTrue(html, html.contains(assets + "/style.css?t="));
            }
        } finally {
            I18nUtil.removeI18n();
            if (previous == null) System.clearProperty("sws.root.path");
            else System.setProperty("sws.root.path", previous);
            StaticFileCacheUtils.getInstance().refreshCacheFileMap();
        }
    }

    private static CacheService cacheFor(BaseDataInitVO init) {
        return (CacheService)
                Proxy.newProxyInstance(
                        CacheService.class.getClassLoader(),
                        new Class<?>[] {CacheService.class},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "getInitData":
                                    return init;
                                case "getPublicWebSiteInfo":
                                    return init.getWebSite();
                                case "getTemplateConfigMapWithCache":
                                    return Map.of();
                                default:
                                    throw new AssertionError(method.getName());
                            }
                        });
    }

    @Test
    public void exportReusesEncodedLinksAndIsolatesPageMutations() {
        var source = new BaseDataInitVO();
        var home = new LogNavDTO();
        home.setUrl("/");
        source.setLogNavs(List.of(home));
        var tag = new TagDTO();
        tag.setText("像素 游戏");
        tag.setId(1L);
        tag.setCount(12L);
        tag.setKeycode(3L);
        source.setTags(List.of(tag));
        var first = request("/blog", "example.com", "/");
        var second = request("/blog", "example.com", "/article.html");
        var snapshot = new StaticPageData(source);
        var tags = snapshot.tags(first, ".html");
        String url = tags.get(0).getUrl();
        assertEquals(
                WebTools.buildEncodedUrl(first, Constants.getArticleUri() + "tag/像素 游戏.html"), url);
        tags.get(0).setText("modified");
        tags.get(0).setUrl("modified");
        tag.setText("next export");
        var copy = snapshot.tags(second, ".html").get(0);
        assertSame(url, copy.getUrl());
        assertEquals("像素 游戏", copy.getText());
        assertEquals(tag.getId(), copy.getId());
        assertEquals(tag.getCount(), copy.getCount());
        assertEquals(tag.getKeycode(), copy.getKeycode());
        assertNotEquals(url, snapshot.tags(second, "").get(0).getUrl());
        assertNotEquals(
                url, snapshot.tags(request("/", "example.com", "/"), ".html").get(0).getUrl());
        var page = snapshot.copy();
        TemplateRenderUtils.fullNavBar(first, ".html", page);
        assertTrue(page.getLogNavs().get(0).getCurrent());
        assertEquals("/", snapshot.copy().getLogNavs().get(0).getUrl());
        assertEquals(
                "next export", new StaticPageData(source).tags(first, ".html").get(0).getText());
    }

    @Test
    public void shouldAppendListTypeAndNameToTitle() {
        StringJoiner title = new StringJoiner(" - ");

        TemplateRenderUtils.appendListPageTitle(title, "Category", "Java");

        assertEquals("Category - Java", title.toString());
    }

    @Test
    public void shouldSkipMissingListTitleParts() {
        StringJoiner title = new StringJoiner(" - ");

        TemplateRenderUtils.appendListPageTitle(title, "Tags", "");
        TemplateRenderUtils.appendListPageTitle(title, null, null);

        assertEquals("Tags", title.toString());
    }

    @Test
    public void shouldResolveNotFoundPageTitle() {
        assertFalse(TemplateRenderUtils.notFoundPageTitle().isEmpty());
    }

    @Test
    public void shouldKeepHomeNavigationInsideContextPath() {
        LogNavDTO home = new LogNavDTO();
        home.setUrl("/");
        BaseDataInitVO init = new BaseDataInitVO();
        init.setLogNavs(List.of(home));
        {
            TemplateRenderUtils.fullNavBar(request("/blog", "example.com", "/"), "", init);
        }

        assertEquals("//example.com/blog/", home.getUrl());
        assertTrue(home.getCurrent());
    }
}

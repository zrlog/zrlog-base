package com.zrlog.blog.web.template;

import static org.junit.Assert.*;

import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.util.PathUtil;
import com.zrlog.business.template.HtmlTemplateProcessor;
import com.zrlog.common.CacheService;
import com.zrlog.common.cache.dto.LogNavDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.data.dto.ArticleDetailDTO;
import com.zrlog.util.I18nUtil;
import com.zrlog.util.StaticFileCacheUtils;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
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

package com.zrlog.blog.web.template;

import static org.junit.Assert.*;

import com.hibegin.http.server.api.HttpRequest;
import com.zrlog.blog.web.util.WebTools;
import com.zrlog.common.Constants;
import com.zrlog.common.cache.dto.LogNavDTO;
import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.StringJoiner;
import org.junit.Test;

public class TemplateRenderUtilsTest {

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

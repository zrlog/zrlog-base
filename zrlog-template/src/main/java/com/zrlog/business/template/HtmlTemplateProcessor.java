package com.zrlog.business.template;

import com.hibegin.common.util.IOUtil;
import com.hibegin.common.util.SecurityUtils;
import com.hibegin.common.util.http.handle.CloseResponseHandle;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.api.HttpRequest;
import com.zrlog.blog.web.util.WebTools;
import com.zrlog.business.plugin.PluginCorePlugin;
import com.zrlog.business.plugin.StaticGenerationBudget;
import com.zrlog.common.vo.AdminTokenVO;
import com.zrlog.plugin.BaseStaticSitePlugin;
import com.zrlog.util.StaticFileCacheUtils;
import com.zrlog.util.ThreadUtils;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.jsoup.select.Elements;

/** 对响应的模板文件生成的 html 进行转化，主要处理静态资源文件和插件相关的逻辑 */
public class HtmlTemplateProcessor {

    private final long startTime;
    private final AtomicLong pluginId = new AtomicLong(0);

    private final String baseUrl;

    private final HttpRequest request;

    private final AdminTokenVO adminTokenVO;

    private final String staticResourceBaseUrl;
    private final PluginCorePlugin pluginCore;
    private volatile boolean failedPlugin;

    public boolean hasFailedPlugin() {
        return failedPlugin;
    }

    private final StaticGenerationBudget budget;

    public HtmlTemplateProcessor(
            HttpRequest request,
            AdminTokenVO adminTokenVO,
            String staticResourceBaseUrl,
            PluginCorePlugin pluginCore) {
        this.pluginCore = pluginCore;
        Object execution =
                request.getAttr() == null
                        ? null
                        : request.getAttr().get(StaticGenerationBudget.REQUEST_ATTRIBUTE);
        this.budget =
                execution instanceof StaticGenerationBudget
                        ? (StaticGenerationBudget) execution
                        : null;
        this.baseUrl = WebTools.getHomeUrl(request);
        this.request = request;
        this.adminTokenVO = adminTokenVO;
        this.startTime = request.getCreateTime();
        this.staticResourceBaseUrl = staticResourceBaseUrl + baseUrl.substring(1);
    }

    private void handlePluginTag(Document document, Map<String, String> replaceMap) {
        Elements plugins = document.select("plugin[name]");
        if (plugins.isEmpty()) {
            return;
        }
        if (budget != null) {
            for (Element tag : plugins) {
                budget.check();
                if (tag.attr("name").isEmpty()) continue;
                tag.attr("data-plugin-id", pluginId.incrementAndGet() + "");
                String uri = "/" + tag.attr("name") + "/" + tag.attr("view").replaceFirst("/", "");
                if (!tag.attr("param").isEmpty()) uri += "?" + tag.attr("param");
                try {
                    String content = pluginCore.renderViewWithinBudget(uri, request, budget);
                    budget.check();
                    replaceMap.put(tag.outerHtml(), content);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "Plugin view rendering interrupted", interrupted);
                } catch (java.io.IOException error) {
                    throw new IllegalStateException("Plugin view rendering failed", error);
                }
            }
            return;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (Element tag : plugins) {
            ExecutorService executorService =
                    ThreadUtils.newFixedThreadPool(Math.min(4, plugins.size()));
            try {
                CompletableFuture<Void> voidCompletableFuture =
                        parseCustomHtmlTag(tag, replaceMap, executorService);
                if (Objects.nonNull(voidCompletableFuture)) {
                    futures.add(voidCompletableFuture);
                }
            } finally {
                executorService.shutdown();
            }
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        }
    }

    public String transform(String htmlStr) {
        if (budget != null) budget.check();
        Document document = Jsoup.parse(htmlStr, "", Parser.htmlParser());
        Map<String, String> replaceMap = new ConcurrentHashMap<>();
        for (Element tag : document.getAllElements()) {
            String tagName = tag.tagName();
            addStaticResourceFlag(tag, tagName);
        }
        handlePluginTag(document, replaceMap);
        String html = document.html();
        for (Map.Entry<String, String> entry : replaceMap.entrySet()) {
            html = html.replace(entry.getKey(), entry.getValue());
        }
        String versionInfo = SecurityUtils.md5(html);
        if (budget != null) budget.check();
        if (BaseStaticSitePlugin.isStaticPluginRequest(request)) {
            return html + "<!--" + versionInfo + "-->";
        }
        return html
                + "<!--"
                + (System.currentTimeMillis() - startTime)
                + "ms("
                + versionInfo
                + ")-->";
    }

    private CompletableFuture<Void> parseCustomHtmlTag(
            Element element, Map<String, String> replaceMap, ExecutorService executorService) {
        String name = element.attr("name");
        if (name.isEmpty()) {
            return null;
        }
        element.attr("data-plugin-id", pluginId.incrementAndGet() + "");
        return CompletableFuture.runAsync(
                () -> {
                    String url =
                            "/"
                                    + element.attr("name")
                                    + "/"
                                    + element.attr("view").replaceFirst("/", "");
                    if (!element.attr("param").isEmpty()) {
                        url += "?" + element.attr("param");
                    }

                    try {
                        CloseResponseHandle handle =
                                BaseStaticSitePlugin.isStaticPluginRequest(request)
                                        ? pluginCore.getContext(
                                                url, HttpMethod.GET, request, adminTokenVO)
                                        : pluginCore.getViewContext(url, request, adminTokenVO);
                        if (handle == null) {
                            failedPlugin = true;
                            replaceMap.put(element.outerHtml(), "");
                            if (BaseStaticSitePlugin.isStaticPluginRequest(request)) {
                                throw new java.io.IOException("Missing plugin response");
                            }
                            return;
                        }
                        if (handle.getT() == null) {
                            throw new java.io.IOException("Missing plugin response");
                        }
                        try (InputStream in = handle.getT().body()) {
                            if (handle.getStatusCode() != 200 || in == null) {
                                throw new java.io.IOException(
                                        "Invalid plugin response, status "
                                                + handle.getStatusCode());
                            }
                            byte[] bytes = IOUtil.getByteByInputStream(in);
                            replaceMap.put(
                                    element.outerHtml(), new String(bytes, StandardCharsets.UTF_8));
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(
                                "Plugin view rendering interrupted", interrupted);
                    } catch (Exception e) {
                        if (BaseStaticSitePlugin.isStaticPluginRequest(request)) {
                            throw new IllegalStateException("Plugin view rendering failed", e);
                        }
                        failedPlugin = true;
                        replaceMap.put(element.outerHtml(), "");
                        java.util.logging.Logger.getLogger(HtmlTemplateProcessor.class.getName())
                                .warning(
                                        "Omitting unavailable plugin view: "
                                                + e.getClass().getSimpleName());
                    }
                },
                executorService);
    }

    private void addStaticResourceFlag(Element tag, String tagName) {
        if ("script".equals(tagName)) {
            String src = tag.attr("src");
            if (!src.isEmpty()) {
                tag.attr("src", tryReplace(src));
            }
        }
        if ("link".equals(tagName)) {
            String src = tag.attr("href");
            if (!src.isEmpty()) {
                tag.attr("href", tryReplace(src));
            }
        }
    }

    private String tryReplace(String href) {
        String uriPath = href;
        if (href.startsWith(staticResourceBaseUrl)) {
            uriPath = href.substring(staticResourceBaseUrl.length());
        } else if (href.startsWith(baseUrl)) {
            uriPath = href.substring(baseUrl.length());
        }
        String flag =
                StaticFileCacheUtils.getInstance().getFileFlagFirstByCache(uriPath.split("\\?")[0]);
        if (flag != null) {
            if (href.contains("?")) {
                href = href + "&t=" + flag;
            } else {
                href = href + "?t=" + flag;
            }
        }
        return href;
    }
}

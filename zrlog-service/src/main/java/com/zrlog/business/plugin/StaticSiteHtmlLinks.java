package com.zrlog.business.plugin;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import org.jsoup.Jsoup;

final class StaticSiteHtmlLinks {

    private StaticSiteHtmlLinks() {}

    static void parseInto(
            File file, String blogHost, Map<String, StaticSitePlugin.HandleState> pageMap)
            throws IOException {
        if (file.getName().endsWith(".js")
                || file.getName().endsWith(".json")
                || file.getName().endsWith(".css")) {
            return;
        }
        for (var link : Jsoup.parse(file).getElementsByTag("a")) {
            String uri = normalizeHref(link.attr("href"), blogHost);
            if (uri.startsWith("/") && uri.endsWith(".html")) {
                pageMap.putIfAbsent(uri, StaticSitePlugin.HandleState.NEW);
            }
        }
    }

    static String normalizeHref(String href, String blogHost) {
        if (href.startsWith("#")) {
            return "";
        }
        if (href.startsWith("javascript:;")) {
            return "";
        }
        int fragment = href.indexOf('#');
        String uri = fragment < 0 ? href : href.substring(0, fragment);
        if (uri.isEmpty()) {
            return "";
        }
        if (uri.startsWith("//")) {
            String baseUrl = "//" + Objects.toString(blogHost, "");
            if (uri.equals(baseUrl)) {
                return "/";
            }
            if (uri.startsWith(baseUrl + "/")) {
                return uri.substring(baseUrl.length());
            }
            return "";
        }
        return uri;
    }
}

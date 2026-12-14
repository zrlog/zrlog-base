package com.zrlog.data;

import com.hibegin.http.server.api.HttpRequest;
import java.util.Map;

/** Render an installed theme with request-local settings, without changing published pages. */
@FunctionalInterface
public interface ThemePreviewRenderer {
    String renderHome(HttpRequest request, String template, Map<String, Object> settings)
            throws Exception;
}

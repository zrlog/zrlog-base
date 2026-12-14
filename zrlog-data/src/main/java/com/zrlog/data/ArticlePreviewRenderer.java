package com.zrlog.data;

import com.hibegin.http.server.api.HttpRequest;
import com.zrlog.data.dto.ArticleDetailDTO;

/** Optional blog capability. The caller owns the snapshot and authorizes the editor. */
@FunctionalInterface
public interface ArticlePreviewRenderer {
    String renderPreview(HttpRequest request, ArticleDetailDTO snapshot) throws Exception;
}

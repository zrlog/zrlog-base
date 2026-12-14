package com.zrlog.data.cache;

import com.zrlog.common.CacheService;
import com.zrlog.data.repository.WebSiteRepository;
import com.zrlog.model.Log;
import com.zrlog.model.WebSite;
import java.sql.SQLException;
import java.util.UUID;

/** A JDBC withdrawal commits its token with the article. WebAPI must prepare it first. */
public final class ArticleVisibility {
    public String token;
    public Long articleVersion;

    public static WebSite change(Log article, boolean transactional) {
        String token = UUID.randomUUID().toString();
        return WebSiteRepository.entry(
                CacheService.ARTICLE_VISIBILITY_KEY,
                transactional ? token : token + ":" + article.getVersion(),
                transactional ? null : article.getId().toString());
    }

    public static String read(WebSiteRepository websites) throws SQLException {
        // Observe the marker and article in the same statement. A page generated between
        // preparation and commit must never share a token with the committed article.
        ArticleVisibility row =
                websites.queryOne(
                        "SELECT w.value AS token,l.version AS articleVersion FROM website w "
                                + "LEFT JOIN log l ON l.logId=w.remark WHERE w.name=?",
                        ArticleVisibility.class,
                        CacheService.ARTICLE_VISIBILITY_KEY);
        if (row == null) return "";
        if (row.token == null || row.token.isEmpty())
            throw new SQLException("Missing article visibility token");
        return row.articleVersion != null && row.token.endsWith(":" + row.articleVersion)
                ? row.token + ":pending"
                : row.token;
    }
}

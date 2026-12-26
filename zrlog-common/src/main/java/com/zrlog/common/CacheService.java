package com.zrlog.common;

import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.dto.TypeDTO;
import com.zrlog.common.cache.dto.UserBasicDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import com.zrlog.common.vo.PublicWebSiteInfo;
import java.util.List;
import java.util.Map;

public interface CacheService {

    String ZRLOG_SQL_VERSION_KEY = "zrlogSqlVersion";

    String ARTICLE_VISIBILITY_KEY = "article_visibility";

    /** Force a check against the shared marker before exporting pages. */
    default String ensurePublicVisibility() {
        return "";
    }

    /** Local public snapshot for visitors. A null revision disables HTML reuse until refreshed. */
    default String cachedPublicVisibility() {
        return ensurePublicVisibility();
    }

    /** Drop article data immediately, even if the next refresh fails. */
    default void invalidatePublicArticles() {}

    long getWebSiteVersion();

    BaseDataInitVO getInitData();

    BaseDataInitVO refreshInitData();

    PublicWebSiteInfo getPublicWebSiteInfo();

    List<TypeDTO> getArticleTypes();

    List<TagDTO> getTags();

    UserBasicDTO getUserInfoById(Long userId);

    Map<String, Object> getTemplateConfigMapWithCache(String template);
}

package com.zrlog.blog.web.template;

import com.google.gson.Gson;
import com.hibegin.http.server.api.HttpRequest;
import com.zrlog.blog.web.util.WebTools;
import com.zrlog.common.Constants;
import com.zrlog.common.cache.dto.TagDTO;
import com.zrlog.common.cache.vo.BaseDataInitVO;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Snapshot common data once per export. Navigation and other mutable fields remain page-local. */
final class StaticPageData {
    private final Gson gson = new Gson();
    private final String pageData;
    private final List<TagDTO> tags;
    private final ConcurrentHashMap<String, List<String>> links = new ConcurrentHashMap<>();

    StaticPageData(BaseDataInitVO data) {
        BaseDataInitVO snapshot = gson.fromJson(gson.toJson(data), BaseDataInitVO.class);
        tags = snapshot.getTags();
        snapshot.setTags(List.of());
        pageData = gson.toJson(snapshot);
    }

    BaseDataInitVO copy() {
        return gson.fromJson(pageData, BaseDataInitVO.class);
    }

    List<TagDTO> tags(HttpRequest request, String suffix) {
        // URLs are relative to the context path. A template may mutate its DTOs.
        String prefix = Constants.getArticleUri() + "tag/";
        List<String> urls =
                links.computeIfAbsent(
                        WebTools.getHomeUrl(request) + prefix + suffix,
                        key -> {
                            List<String> values = new ArrayList<>(tags.size());
                            for (TagDTO tag : tags)
                                values.add(
                                        WebTools.buildEncodedUrl(
                                                request, prefix + tag.getText() + suffix));
                            return values;
                        });
        List<TagDTO> result = new ArrayList<>(tags.size());
        for (int i = 0; i < tags.size(); i++) {
            TagDTO tag = tags.get(i);
            TagDTO copy = new TagDTO();
            copy.setId(tag.getId());
            copy.setText(tag.getText());
            copy.setCount(tag.getCount());
            copy.setKeycode(tag.getKeycode());
            copy.setUrl(urls.get(i));
            result.add(copy);
        }
        return result;
    }
}

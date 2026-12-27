package com.zrlog.business.plugin;

import com.hibegin.http.server.api.HttpRequest;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Shared by the internal requests of exactly one export. Never retain request or page objects. */
public final class StaticRenderContext {
    private static final String ATTRIBUTE = StaticRenderContext.class.getName();
    private final ConcurrentHashMap<Class<?>, Object> resources = new ConcurrentHashMap<>();

    void attach(HttpRequest request) {
        request.getAttr().put(ATTRIBUTE, this);
    }

    public static StaticRenderContext from(HttpRequest request) {
        var attributes = request.getAttr();
        Object context = attributes == null ? null : attributes.get(ATTRIBUTE);
        return context instanceof StaticRenderContext ? (StaticRenderContext) context : null;
    }

    public <T> T resource(Class<T> type, Supplier<T> factory) {
        return type.cast(resources.computeIfAbsent(type, ignored -> factory.get()));
    }
}

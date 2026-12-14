package com.zrlog.business.plugin;

import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.impl.SimpleHttpResponse;
import java.io.*;
import java.util.Objects;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/** 静态化核心逻辑，拦截 httpResponse 的 body 写入到文件 */
public class BodySaveResponse extends SimpleHttpResponse implements AutoCloseable {

    private final File cacheFile;
    private final Lock initLock = new ReentrantLock();
    private final boolean requiredStatusCodeSuccess;
    private final int additionalAcceptedStatusCode;
    private final StaticGenerationBudget budget;
    private OutputStream outputStream;
    private int statusCode;
    private RuntimeException generationFailure;

    public BodySaveResponse(
            HttpRequest request,
            ResponseConfig responseConfig,
            boolean requiredStatusCodeSuccess,
            StaticSitePlugin staticSitePlugin) {
        this(request, responseConfig, requiredStatusCodeSuccess, 200, staticSitePlugin);
    }

    BodySaveResponse(
            HttpRequest request,
            ResponseConfig responseConfig,
            boolean requiredStatusCodeSuccess,
            int additionalAcceptedStatusCode,
            StaticSitePlugin staticSitePlugin) {
        this(
                request,
                responseConfig,
                requiredStatusCodeSuccess,
                additionalAcceptedStatusCode,
                staticSitePlugin,
                null);
    }

    BodySaveResponse(
            HttpRequest request,
            ResponseConfig responseConfig,
            boolean requiredStatusCodeSuccess,
            int additionalAcceptedStatusCode,
            StaticSitePlugin staticSitePlugin,
            StaticGenerationBudget budget) {
        this(
                request,
                responseConfig,
                requiredStatusCodeSuccess,
                additionalAcceptedStatusCode,
                staticSitePlugin,
                budget,
                null);
    }

    BodySaveResponse(
            HttpRequest request,
            ResponseConfig responseConfig,
            boolean requiredStatusCodeSuccess,
            int additionalAcceptedStatusCode,
            StaticSitePlugin staticSitePlugin,
            StaticGenerationBudget budget,
            StaticPageBatch batch) {
        super(request, responseConfig);
        this.budget = budget;
        if (budget != null) budget.check();
        this.additionalAcceptedStatusCode = additionalAcceptedStatusCode;
        File destination = buildCacheFile(staticSitePlugin);
        this.cacheFile =
                batch == null || destination == null ? destination : batch.stage(destination);
        if (Objects.nonNull(cacheFile)) {
            if (cacheFile.exists()) {
                cacheFile.delete();
            }
            cacheFile.getParentFile().mkdirs();
        }
        this.requiredStatusCodeSuccess = requiredStatusCodeSuccess;
    }

    private File buildCacheFile(StaticSitePlugin staticSitePlugin) {
        if (Objects.isNull(staticSitePlugin)) {
            return null;
        }
        File cacheFile = staticSitePlugin.loadCacheFile(request);
        if (request.getUri().contains(".")) {
            return cacheFile;
        }
        if (!request.getUri().startsWith("/admin")) {
            return cacheFile;
        }
        // 如果没有文件后缀的情况下，默认为需要服务端的渲染，添加文件后缀，便于 cdn 服务，通过后缀自动渲染为网页
        return new File(cacheFile + ".html");
    }

    @Override
    protected boolean needChunked(InputStream inputStream, long bodyLength) {
        return false;
    }

    @Override
    protected byte[] wrapperBaseResponseHeader(int statusCode) {
        this.statusCode = statusCode;
        return super.wrapperBaseResponseHeader(statusCode);
    }

    @Override
    protected void send(byte[] bytes, boolean body, boolean close) {
        try {
            if (generationFailure != null) throw generationFailure;
            if (budget != null) budget.remainingMillis();
            sendBody(bytes, body, close);
        } catch (RuntimeException error) {
            generationFailure = error;
            throw error;
        }
    }

    private void sendBody(byte[] bytes, boolean body, boolean close) {
        if (Objects.isNull(cacheFile)) {
            return;
        }
        if (bytes.length == 0) {
            return;
        }
        if (!body) {
            return;
        }
        if (statusCode != 200
                && statusCode != additionalAcceptedStatusCode
                && requiredStatusCodeSuccess) {
            return;
        }
        if (budget == null) initLock.lock();
        else {
            try {
                if (!initLock.tryLock(
                        budget.remainingMillis(), java.util.concurrent.TimeUnit.MILLISECONDS))
                    throw new IllegalStateException(
                            "Static response initialization time budget exhausted");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                        "Static response initialization interrupted", interrupted);
            }
        }
        try {
            if (Objects.isNull(this.outputStream)) {
                try {
                    this.outputStream = new FileOutputStream(cacheFile);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        } finally {
            initLock.unlock();
        }
        try {
            this.outputStream.write(bytes);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public File getCacheFile() {
        if (statusCode != 200 && statusCode != additionalAcceptedStatusCode) {
            return null;
        }
        return cacheFile;
    }

    void checkGenerationCompleted() {
        if (generationFailure != null) throw generationFailure;
    }

    @Override
    public void close() throws Exception {
        if (Objects.isNull(outputStream)) {
            return;
        }
        this.outputStream.close();
    }
}

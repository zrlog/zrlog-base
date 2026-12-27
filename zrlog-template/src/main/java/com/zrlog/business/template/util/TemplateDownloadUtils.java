package com.zrlog.business.template.util;

import com.hibegin.common.util.EnvKit;
import com.hibegin.common.util.FileUtils;
import com.hibegin.common.util.LoggerUtil;
import com.hibegin.common.util.StringUtils;
import com.hibegin.common.util.ZipUtil;
import com.hibegin.common.util.http.HttpUtil;
import com.hibegin.common.util.http.handle.HttpFileHandle;
import com.hibegin.http.server.util.PathUtil;
import com.zrlog.business.service.TemplateInfoHelper;
import com.zrlog.business.type.TemplateType;
import com.zrlog.common.Constants;
import com.zrlog.common.exception.ArgsException;
import com.zrlog.util.BlogBuildInfoUtil;
import com.zrlog.util.StaticFileCacheUtils;
import com.zrlog.util.ZrLogUtil;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public class TemplateDownloadUtils {

    private static final Logger LOGGER = LoggerUtil.getLogger(TemplateDownloadUtils.class);
    private static final Pattern PREVIEW_PATH =
            Pattern.compile(
                    Pattern.quote(Constants.TEMPLATE_BASE_PATH)
                            + "[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    public static void installByUrl(String downloadUrl)
            throws IOException, URISyntaxException, InterruptedException {
        if (StringUtils.isEmpty(downloadUrl)) {
            return;
        }
        HttpFileHandle fileHandle =
                (HttpFileHandle)
                        HttpUtil.getInstance()
                                .sendGetRequest(
                                        downloadUrl + "?t=" + System.currentTimeMillis(),
                                        new HttpFileHandle(
                                                PathUtil.getStaticFile(Constants.TEMPLATE_BASE_PATH)
                                                        .toString()),
                                        new HashMap<>());
        if (!fileHandle.getT().exists()) {
            return;
        }
        String templateName =
                downloadUrl.substring(downloadUrl.lastIndexOf("/") + 1).replace(".zip", "");
        LOGGER.info("Download template [" + templateName + "] success");
        installByZipFile(fileHandle.getT(), Constants.TEMPLATE_BASE_PATH + templateName);
        // delete zip file
        fileHandle.getT().delete();
    }

    public static void installByZipFile(File zipFile, String templatePath) throws IOException {
        ZipUtil.unZip(zipFile.toString(), PathUtil.getStaticFile(templatePath).toString());
        installed(templatePath);
    }

    private static void installed(String templatePath) {
        StaticFileCacheUtils.getInstance().refreshCacheFileMap();
        LOGGER.info("Install template [" + new File(templatePath).getName() + "] success");
    }

    /** Resolve only the requested local theme. A preview never downloads a missing theme. */
    public static void preparePreviewTemplate(String templatePath) {
        if (templatePath == null || !PREVIEW_PATH.matcher(templatePath).matches()) {
            throw new ArgsException("template");
        }
        if (TemplateInfoHelper.isDefaultTemplate(templatePath)) return;
        Path directory = PathUtil.getStaticFile(templatePath).toPath();
        if (hasMetadata(directory)) return;
        File archive = getTemplateZipFile(templatePath);
        if (!archive.isFile()) throw new ArgsException("template");
        try {
            unpackForPreview(archive, directory, templatePath);
        } catch (IOException e) {
            LOGGER.warning("Cannot prepare preview theme " + templatePath + ": " + e.getMessage());
            throw new ArgsException("template");
        }
    }

    private static boolean hasMetadata(Path directory) {
        return Files.isRegularFile(directory.resolve(TemplateType.STANDARD.getInfoFile()))
                || Files.isRegularFile(directory.resolve(TemplateType.NODE_JS.getInfoFile()))
                || Files.isRegularFile(directory.resolve(TemplateType.NODE_JS.getConfigFile()));
    }

    private static synchronized void unpackForPreview(
            File archive, Path directory, String templatePath) throws IOException {
        if (hasMetadata(directory)) return;
        // Never publish a partial theme or replace a customized directory.
        if (Files.exists(directory)) {
            if (!Files.isDirectory(directory) || Files.isSymbolicLink(directory))
                throw new ArgsException("template");
            try (var entries = Files.list(directory)) {
                if (entries.findAny().isPresent()) throw new ArgsException("template");
            }
        }
        Path parent = Files.createDirectories(directory.getParent());
        Path staging = Files.createTempDirectory(parent, ".preview-");
        try {
            ZipUtil.unZip(archive.toString(), staging.toString());
            if (!hasMetadata(staging)) throw new ArgsException("template");
            Files.move(staging, directory, StandardCopyOption.REPLACE_EXISTING);
            installed(templatePath);
        } finally {
            FileUtils.deleteFile(staging.toString());
        }
    }

    private static File getTemplateZipFile(String templatePath) {
        if (EnvKit.isFaaSMode()) {
            File file =
                    PathUtil.safeAppendFilePath(
                            ZrLogUtil.getFaaSRoot() + "/static/", templatePath + ".zip");
            if (file.exists()) {
                return file;
            }
        }
        return PathUtil.getStaticFile(templatePath + ".zip");
    }

    public static boolean exists(String templatePath) {
        File file = PathUtil.getStaticFile(templatePath);
        return file.exists();
    }

    public static void installByTemplateName(String templatePath, boolean forceUpdate)
            throws IOException, URISyntaxException, InterruptedException {
        if (!forceUpdate && exists(templatePath)) {
            return;
        }
        File zipFile = getTemplateZipFile(templatePath);
        if (zipFile.exists()) {
            installByZipFile(zipFile, templatePath);
            return;
        }
        File file = PathUtil.getStaticFile(templatePath);
        installByUrl(
                BlogBuildInfoUtil.getResourceDownloadUrl()
                        + "/attachment/template/"
                        + file.getName()
                        + ".zip");
    }
}

package com.zrlog.data.util;

import com.zrlog.common.vo.LockVO;
import com.zrlog.data.exception.DAOException;
import com.zrlog.data.repository.WebSiteRepository;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

/** Lists and administratively clears database-backed locks, independent of their implementation. */
public class LockManager {
    public static final String LOCK_PREFIX = "lock_";
    private final jakarta.inject.Provider<WebSiteRepository> websites;

    @Inject
    public LockManager(jakarta.inject.Provider<WebSiteRepository> websites) {
        this.websites = Objects.requireNonNull(websites);
    }

    public static String storageKey(String name) {
        Objects.requireNonNull(name);
        return name.startsWith(LOCK_PREFIX) ? name : LOCK_PREFIX + name;
    }

    public List<LockVO> getLocks() throws SQLException {
        var rows =
                websites.get()
                        .queryList(
                                "SELECT name,remark,value AS recoveryId FROM website WHERE name LIKE ? ESCAPE '!'",
                                LockVO.class,
                                LOCK_PREFIX.replace("_", "!_") + "%");
        for (var lock : rows) {
            // Never return the database owner token to the client.
            lock.setRecoveryId(recoveryId(lock.getName(), lock.getRecoveryId()));
            lock.setName(lock.getName().substring(LOCK_PREFIX.length()));
        }
        return rows;
    }

    private static String recoveryId(String key, String owner) {
        if (!key.matches("lock_write_article_[1-9][0-9]{0,9}")
                || owner == null
                || owner.isBlank()) {
            return null;
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                            digest.digest((key + "/" + owner).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Only after the operator has confirmed that the previous writer has stopped. */
    public boolean releaseArticleLock(int articleId, String expected) throws SQLException {
        if (articleId <= 0 || expected == null || expected.isBlank()) return false;
        String key = storageKey("write_article_" + articleId);
        var repository = websites.get();
        String owner = repository.findValueByName(key);
        if (!matchesArticleLock(articleId, expected, owner)) return false;
        // The old writer might release and a new writer acquire between the read and the delete.
        return repository.deleteWhere("name=? AND value=?", key, owner) == 1;
    }

    public static boolean matchesArticleLock(int articleId, String expected, String owner) {
        return articleId > 0
                && expected != null
                && expected.equals(recoveryId(storageKey("write_article_" + articleId), owner));
    }

    /** The caller must stop protected work first; clearing a record does not cancel that work. */
    public void releaseLock(String name) {
        try {
            String key = storageKey(name);
            String owner = websites.get().findValueByName(key);
            if (owner != null) websites.get().deleteLock(key, owner);
        } catch (SQLException failure) {
            throw new DAOException(failure);
        }
    }
}

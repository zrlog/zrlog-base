package com.zrlog.business.rest.response;

import com.zrlog.common.vo.Version;
import java.io.Serializable;

public class CheckVersionResponse implements Serializable {

    private Boolean upgrade;
    private Version version;
    private Long publishedAt;
    private Long checkedAt;

    public Boolean getUpgrade() {
        return upgrade;
    }

    public void setUpgrade(Boolean upgrade) {
        this.upgrade = upgrade;
    }

    public Version getVersion() {
        return version;
    }

    public void setVersion(Version version) {
        this.version = version;
        this.publishedAt =
                version == null || version.getBuildDate() == null
                        ? null
                        : version.getBuildDate().getTime();
    }

    public Long getPublishedAt() {
        return publishedAt;
    }

    public Long getCheckedAt() {
        return checkedAt;
    }

    public void setCheckedAt(Long checkedAt) {
        this.checkedAt = checkedAt;
    }
}

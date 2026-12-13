package com.miyu.backend.pojo.entity;

import com.miyu.backend.pojo.vo.FileInfo;

/** 当前文件和版本的分享资格。文件停用、无有效版本或密级禁止分享时，已有分享也不再交付。 */
public record ShareTarget(FileInfo info, String state, String mediaType) {
    public boolean allowed() {
        return "ACTIVE".equals(state) && info.versionId() != null && !"RESTRICTED".equals(info.securityLevel());
    }
}

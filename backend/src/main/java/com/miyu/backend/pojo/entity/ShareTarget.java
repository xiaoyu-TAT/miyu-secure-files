package com.miyu.backend.pojo.entity;

import com.miyu.backend.pojo.vo.FileInfo;

/** 当前文件和版本的分享资格。文件停用、无有效版本或密级禁止分享时，已有分享也不再交付。 */
public record ShareTarget(
        FileInfo info,    // 分享指向的文件及其当前版本
        String state,     // 文件生命周期状态，仅 ACTIVE 可以继续判断分享资格
        String mediaType  // 当前版本的媒体类型，用于判断能否生成预览
) {
    /** 分享至少需要可用文件、当前版本和允许分享的密级，随后还需校验创建者和收件人资格。 */
    public boolean allowed() {
        return "ACTIVE".equals(state) && info.versionId() != null && !"RESTRICTED".equals(info.securityLevel());
    }
}

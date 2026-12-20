package com.miyu.backend.ai.campus;

import java.util.List;
import java.util.UUID;

import com.miyu.backend.pojo.dto.RequestContext;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 湖南工商大学知识库的身份、目录与问答数据。请求身份由服务端填充，答复只包含复核后的版本。
 * 检索流程见 HutbKnowledgeService，发布与权限复核见 HutbKnowledgeStore。
 */
public final class HutbKnowledge {
    private HutbKnowledge() {}

    /** 目录中的一条可读资料。页面展示示例问句，打开引用时使用资料与版本两个编号。 */
    public record Topic(
            String topic, // 资料所属的业务主题
            String title, // 当前可读的资料标题
            String question, // 首条示例问法
            UUID fileId, // 资料的稳定编号
            UUID versionId // 目录查询时可读的具体版本编号
    ) {}

    /** 一次知识库访问所需的服务端身份，由 HutbKnowledgeController 从当前请求和会话中取得。 */
    public record Subject(
            RequestContext call, // 操作人、请求追踪号等审计上下文
            UUID sessionId // 当前登录会话编号，供检索和发布前再次验明身份
    ) {}

    /** 本地答复所引用的确切版本。用户点开引用时仍须通过服务端权限检查。 */
    public record Citation(
            UUID fileId, // 被引用的资料编号
            UUID versionId, // 本次答复复核通过的版本编号
            String title, // 发布复核时读取的资料标题
            @JsonInclude(JsonInclude.Include.NON_NULL) String publishedAt // 校园来源的发布日期，各来源日期不一致或无此信息时省略
    ) {}

    /** 公开网页来源。网页地址由搜索结果提供，生成摘要时用本轮序号指向此对象。 */
    public record WebCitation(
            String title, // 网页标题，清洗后为空时使用主机名
            String url, // 校验并规范化后的公开网页地址
            @JsonInclude(JsonInclude.Include.NON_NULL) String publishedAt, // 搜索结果中可解析的发布时间，未知时省略
            @JsonInclude(JsonInclude.Include.NON_NULL) String snippet // 过滤并截短的网页摘录，没有可用摘录时省略
    ) {
        public WebCitation(String title, String url) { this(title, url, null, null); }
    }

    /** 独立展示的联网结果，网页引用与本地资料引用分开维护。 */
    public record WebAnswer(
            String status, // 网页搜索或摘要状态，如 FOUND 表示找到网页，ANSWERED 表示已有摘要
            String answer, // 根据公开网页生成的摘要，仅有链接或未命中时为空串
            List<WebCitation> citations // 有摘要时列出其引用的网页，仅搜索时列出可展示的结果
    ) {}

    /** 一次问答的发布结果。前端分别判断本地证据和联网结果，避免把网页摘要当作内部资料。 */
    public record Answer(
            // 本轮追踪和处理状态
            UUID requestId, // 本轮问答的请求追踪号，可关联审计事件
            String mode, // 本地答复方式，EXTRACTIVE 表示摘取原文
            String status, // 本地资料是否足以回答，依据不足时清空本地答案和引用
            String retrieval, // 检索方式，NONE 未命中，LEXICAL 词法匹配，SEMANTIC 语义匹配
            String generation, // 模型实际运行状态，可区分未执行、关闭、回退和成功调用

            // 可交付的答案与依据
            List<String> answer, // 本地答复的各条内容，按展示顺序排列
            List<Citation> citations, // 发布时仍可查看的本地资料及版本
            @JsonInclude(JsonInclude.Include.NON_NULL) WebAnswer web // 可选的公开网页结果，纯本地答复时省略
    ) {}
}

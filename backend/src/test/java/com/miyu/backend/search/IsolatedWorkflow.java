package com.miyu.backend.search;

import com.miyu.backend.config.LocalDemoAccounts;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.ApprovalService;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仅随隔离浏览器测试编译。原有 Spring Boot、MySQL、Lucene、Java 凭据检查、Dify 编排与回调全部执行。
 * 仅把两个公网目标替换为固定的向量和候选编号。此类不进产品包，不允许由页面选择提供商或运行模式。
 */
@TestConfiguration(proxyBeanMethods=false)
@ConditionalOnProperty(name="miyu.test.hybrid",havingValue="true")
public class IsolatedWorkflow {
    private static final String TEXT="部门例会安排已放在内网,参会同事请提前准备。";
    private static final String QUERY="部门例会如何安排";
    private static final AtomicInteger documents=new AtomicInteger();
    private static final AtomicInteger questions=new AtomicInteger();
    private static final AtomicInteger workflows=new AtomicInteger();
    private static final AtomicInteger answers=new AtomicInteger();
    private static final AtomicInteger unexpected=new AtomicInteger();

    private static final CountDownLatch selected=new CountDownLatch(1);
    private static final CountDownLatch resume=new CountDownLatch(1);
    private static volatile boolean hold;

    @Bean @Primary
    ProviderExchange localOnlyExchange(@Value("${miyu.test.private-directory}") Path credentials) {
        return new ProviderExchange(true,credentials) {
            @Override JsonNode post(Target target,Map<String,Object> fields,BooleanSupplier authorized) {
                if (target==Target.WORKFLOW) {
                    // Java 只真正发往本次启动的回环服务，Dify 真正发起一次受控的 /choose 回调。
                    var inputs=JSON.valueToTree(fields.get("inputs"));
                    if (!QUERY.equals(inputs.path("question").asString()) ||
                            !JSON.valueToTree(List.of(TEXT)).equals(JSON.readTree(inputs.path("evidence").asString()))) {
                        unexpected.incrementAndGet();
                        throw new ModelTransport.Unavailable();
                    }
                    workflows.incrementAndGet();
                    return super.post(target,fields,authorized);
                }
                if (!authorized.getAsBoolean()) throw new ModelTransport.Unavailable();
                if (target==Target.VECTOR) {
                    if (List.of(TEXT).equals(fields.get("input"))) documents.incrementAndGet();
                    else if (List.of(QUERY).equals(fields.get("input"))) questions.incrementAndGet();
                    else {
                        unexpected.incrementAndGet();
                        throw new ModelTransport.Unavailable();
                    }
                    float[] values=new float[CloudProviders.DIMENSIONS];
                    values[1]=1;
                    return JSON.valueToTree(Map.of("data",List.of(Map.of("index",0,"embedding",values))));
                }
                if (target==Target.CHOOSE) {
                    var input=JSON.valueToTree(fields.get("messages")).path(1).path("content").asString();
                    if (JSON.valueToTree(Map.of("question",QUERY,"evidence",List.of(TEXT))).equals(JSON.readTree(input))) {
                        answers.incrementAndGet();
                        if (hold) {
                            selected.countDown();
                            try {
                                if (!resume.await(8,TimeUnit.SECONDS)) throw new ModelTransport.Unavailable();
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                                throw new ModelTransport.Unavailable();
                            }
                        }
                        return JSON.valueToTree(Map.of("choices",List.of(Map.of("finish_reason","stop",
                                "message",Map.of("content","{\"matches\":[1]}")))));
                    }
                }
                unexpected.incrementAndGet();
                throw new ModelTransport.Unavailable();
            }
        };
    }

    /** 每次重启都是独立 JVM。第二阶段只能读取原有密文向量，不能再次发送已处理的文件。 */
    public static void verify(boolean restart,JdbcClient db,EnterpriseSearch search,ApprovalService approvals)
            throws Exception {
        assertThat(unexpected.get()).isZero();
        assertThat(documents.get()).isEqualTo(restart?0:1);
        assertThat(questions.get()).isOne();
        assertThat(workflows.get()).isOne();
        assertThat(answers.get()).isOne();
        assertThat(count(db,"SELECT COUNT(*) FROM file_versions")).isOne();
        assertThat(count(db,"SELECT COUNT(*) FROM file_versions WHERE storage_backend='MINIO'")).isOne();
        assertThat(count(db,"SELECT COUNT(*) FROM file_ai_reviews WHERE status='"+(restart?"WITHDRAWN":"APPROVED")+"'")).isOne();
        assertThat(count(db,"SELECT COUNT(*) FROM file_search_state WHERE embedding='READY' AND LENGTH(vector_blob)=4124"))
                .isEqualTo(restart?0:1);
        assertThat(count(db,"SELECT COUNT(*) FROM audit_events WHERE action='FILE_VECTOR_STARTED'")).isOne();
        assertThat(count(db,"SELECT COUNT(*) FROM audit_events WHERE action='FILE_VECTOR_READY'")).isOne();
        assertThat(count(db,"SELECT COUNT(*) FROM audit_events WHERE action='FILE_SEARCH_SOURCE' AND reason_code='HYBRID'"))
                .isEqualTo(restart?2:1);
        int denied=restart?0:revokeWhileWaiting(db,search,approvals);
        assertThat(count(db,"SELECT COUNT(*) FROM audit_events WHERE action='FILE_SEARCH_QUESTION'")).isEqualTo(restart?3:2);
        assertThat(count(db,"SELECT COUNT(*) FROM audit_events WHERE action='FILE_SEARCH_CONTEXT' AND ai_review_id IS NOT NULL"))
                .isEqualTo(restart?3:2);
        assertThat(count(db,"SELECT COUNT(*) FROM audit_events WHERE action='FILE_SEARCH' AND outcome='DENIED'"))
                .isGreaterThanOrEqualTo(1);
        // 只交给本机验收脚本固定格式的计数。不打印请求、响应、提供商或任何业务编号。
        System.out.printf("HYBRID_COUNTS %d %d %d%n",documents.get(),answers.get(),denied);
    }

    private static long count(JdbcClient db,String sql) { return db.sql(sql).query(Long.class).single(); }
    private static RequestContext call(UUID id) { return new RequestContext(id,UUID.randomUUID(),"127.0.0.1"); }

    /** 确认另一连接能在等待模型时完成撤权。旧资料已送出，迟到的回答和引用不得再交给申请人。 */
    private static int revokeWhileWaiting(JdbcClient db,EnterpriseSearch search,ApprovalService approvals) throws Exception {
        var owner=UUID.fromString(LocalDemoAccounts.UPLOAD_EMPLOYEE);
        var reader=UUID.fromString(db.sql("SELECT id FROM accounts WHERE username='applicant'").query(String.class).single());
        var file=UUID.fromString(db.sql("SELECT file_id FROM file_search_state").query(String.class).single());
        var grant=approvals.grant(call(owner),file,reader,false,Instant.now().plusSeconds(3600),null);
        var request=call(reader);
        hold=true;
        var response=CompletableFuture.supplyAsync(()-> {
            try {
                search.query(request,new EnterpriseModels.Question(QUERY,"FILE",file,null,null,true));
                return 200;
            } catch (FileWorkflowException denied) { return denied.status(); }
        });
        try {
            assertThat(selected.await(12,TimeUnit.SECONDS)).isTrue();
            approvals.revoke(call(owner),file,grant.id());
            assertThat(response.isDone()).isFalse();
        } finally {
            hold=false;
            resume.countDown();
        }
        int denied=response.get(12,TimeUnit.SECONDS);
        assertThat(denied).isEqualTo(404);
        assertThat(answers.get()).isEqualTo(2);
        assertThat(workflows.get()).isEqualTo(2);
        assertThat(unexpected.get()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE request_id=? AND action='FILE_SEARCH_SOURCE'")
                .param(request.requestId().toString()).query(Long.class).single()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE request_id=? AND action='FILE_SEARCH' AND outcome='DENIED'")
                .param(request.requestId().toString()).query(Long.class).single()).isOne();
        return denied;
    }
}

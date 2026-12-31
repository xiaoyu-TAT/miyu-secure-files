package com.miyu.backend.search;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.search.EnterpriseModels.*;
import com.miyu.backend.search.SearchCatalog.Row;
import com.miyu.backend.search.engine.Hit;
import com.miyu.backend.search.engine.Redaction;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static com.miyu.backend.search.SearchCatalog.*;

/**
 * 企业正文搜索入口。先按可读范围查，再按整个范围判断是否允许云端处理，最后锁定实际出处并再次复核。
 * 用户只选用本机时不会初始化模型通道。拒绝、超时、越界引用等均不记录原始问题或模型文本。
 */
@Service
@Profile("mysql")
public class EnterpriseSearch {
    private final SearchCatalog catalog;
    private final SearchDocuments documents;
    private final SearchLifecycle life;
    private final FileRepository files;
    private final UserRepository users;
    private final ModelTransport model;
    private final TransactionTemplate tx;

    public EnterpriseSearch(SearchCatalog catalog, SearchDocuments documents, SearchLifecycle life,
                            FileRepository files, UserRepository users,
                            ModelTransport model, PlatformTransactionManager manager) {
        this.catalog=catalog;
        this.documents=documents;
        this.life=life;
        this.files=files;
        this.users=users;
        this.model=model;
        this.tx=new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Result query(RequestContext call, Question input) {
        var attempt=new Attempt();
        try {
            validate(input);
            var scope=tx.execute(status -> snapshot(call,input));
            var ready=scope.stream().filter(this::available).collect(Collectors.toMap(Row::generation,r -> r));
            // 混检只能使用本轮已收集到的全部批次。若最后一份在收集后才重载完成，
            // 不能拿较新的就绪状态放行旧集合，否则问题已经外发，却只搜索了部分文件。
            String reason=route(input,scope,ready.size()==scope.size());
            if (reason==null) {
                try {
                    var result=assisted(call,input,scope,ready,attempt);
                    if (result!=null) return result;
                    reason="NO_EVIDENCE";
                } catch (ModelTransport.Unavailable invalid) {
                    reason="MODEL_UNAVAILABLE";
                }
            }
            // 外部服务失败后重新做纯本机排序。不能把混合候选、模型错误消息当作本机命中复用。
            var sources=match(ready,input.question(),null);
            var result=new Result("LOCAL",reason,attempt.stage,scope.size(),ready.size(),sources,null,List.of());
            return finish(call,input,scope,ready,result);
        } catch (FileWorkflowException refused) {
            denied(call,"FILE_SEARCH",refused);
            throw refused;
        }
    }

    private void validate(Question input) {
        if (input==null || input.question()==null || input.question().isBlank() || input.question().length()>512 ||
                input.question().codePoints().anyMatch(Character::isISOControl) ||
                input.scope()==null || !Set.of("MINE","READABLE","FOLDER","FILE").contains(input.scope()) ||
                (Set.of("FOLDER","FILE").contains(input.scope())!=(input.targetId()!=null)) ||
                input.level()!=null && !Set.of("PUBLIC","INTERNAL","CONFIDENTIAL","RESTRICTED").contains(input.level()) ||
                input.format()!=null && !Set.of("txt","pdf","docx","xlsx","pptx").contains(input.format())) throw invalid();
    }

    private List<Row> snapshot(RequestContext call, Question input) {
        if (!users.lockForAuthorization(call.actorId()).mayWorkWithFiles()) throw new FileWorkflowException(403,"FORBIDDEN");
        return catalog.scope(call.actorId(),input);
    }

    private boolean available(Row row) {
        return "READY".equals(row.state()) && documents.contains(row.generation());
    }

    /** 只有所有可读版本均有独立许可与本机向量，才能发送这个问题。没有命中高密片段也不例外。 */
    private String route(Question input,List<Row> scope) {
        // 后续外发、编排和展示前，调用方已核对整份初始集合相同，还要检查此刻的内存索引。
        return route(input,scope,true);
    }

    private String route(Question input,List<Row> scope,boolean capturedAll) {
        if (scope.isEmpty()) return "EMPTY_SCOPE";
        if (!Boolean.TRUE.equals(input.cloud())) return "LOCAL_SELECTED";
        if (Redaction.sensitive(input.question())) return "SENSITIVE_QUESTION";
        if (scope.stream().anyMatch(r -> !ordinary(r.level()))) return "PROTECTED_SCOPE";
        if (!capturedAll || scope.stream().anyMatch(r -> !available(r))) return "INCOMPLETE_SCOPE";
        if (scope.stream().anyMatch(r -> !r.approved())) return "NOT_APPROVED";
        if (!model.enabled()) return "MODEL_UNAVAILABLE";
        if (scope.stream().anyMatch(r -> !"READY".equals(r.embedding()) || !documents.hasVectors(r.generation())))
            return "VECTOR_UNAVAILABLE";
        return null;
    }

    /** 每个请求单独记录进入的最后一步。超时只能说明没有可靠回执，不能认定云端未收到。 */
    private static final class Attempt {
        String stage="NONE";
    }

    private Result assisted(RequestContext call,Question input,List<Row> before,Map<UUID,Row> ready,Attempt attempt) {
        String question=Redaction.mask(input.question());
        if (Redaction.sensitive(question)) throw new ModelTransport.Unavailable();
        var gate=(java.util.function.BooleanSupplier) () -> approved(call,input,before);
        if (!gate.getAsBoolean()) throw conflict("SEARCH_SCOPE_CHANGED");
        // 记的是经过本次授权检查、准备尝试外发，收件方实际收到与否无法由本机确认。
        attempt.stage="QUESTION";
        tx.executeWithoutResult(status -> life.record(call,"FILE_SEARCH_QUESTION","SUCCESS",null,null,null,
                call.actorId(),"QUESTION_PERMITTED"));
        var vectors=model.embed(List.of(question),gate);
        if (vectors.size()!=1 || vectors.getFirst().length!=CloudProviders.DIMENSIONS) throw new ModelTransport.Unavailable();
        var matches=match(ready,input.question(),vectors.getFirst());
        if (matches.isEmpty()) return null;
        var evidence=matches.stream().limit(8).map(Source::excerpt).toList();
        if (!gate.getAsBoolean()) throw conflict("SEARCH_SCOPE_CHANGED");
        // 每个可能发送的文件只记一条依据。只用前八个候选，未入选的其他文件不应被记成上下文。
        attempt.stage="CONTEXT";
        tx.executeWithoutResult(status -> {
            var distinct=new HashSet<UUID>();
            for (var source:matches.subList(0,evidence.size())) {
                var row=ready.get(source.generation());
                if (distinct.add(row.id())) life.record(call,"FILE_SEARCH_CONTEXT","SUCCESS",row.id(),row.version(),
                        row.review(),call.actorId(),"CONTEXT_PERMITTED");
            }
        });
        var selected=model.select(question,evidence,gate);
        if (selected.isEmpty()) return null;
        if (selected.size()>3 || new HashSet<>(selected).size()!=selected.size() ||
                selected.stream().anyMatch(n -> n==null || n<1 || n>evidence.size())) throw new ModelTransport.Unavailable();
        // 只组装本地原有片段，在前端逐条标出出处。上游不能生成文句、替换文件或添加链接。
        String answer=selected.stream().map(n -> evidence.get(n-1)+" ["+n+"]").collect(Collectors.joining("\n"));
        return finish(call,input,before,ready,new Result("HYBRID","WITH_SOURCES",attempt.stage,before.size(),ready.size(),
                matches,answer,List.copyOf(selected)));
    }

    /** 出站前及 Dify 触发回调时都会重新获取读权限，标识相同才允许用先前生成的上下文。 */
    private boolean approved(RequestContext call, Question input, List<Row> before) {
        try {
            return Boolean.TRUE.equals(tx.execute(status -> {
                var current=snapshot(call,input);
                return before.equals(current) && route(input,current)==null;
            }));
        } catch (FileWorkflowException changed) { return false; }
    }

    private List<Source> match(Map<UUID,Row> allowed,String question,float[] vector) {
        List<Source> result=new ArrayList<>();
        for (Hit hit:documents.find(allowed.keySet(),question,vector)) {
            Row row=allowed.get(hit.generation());
            if (row==null) throw conflict("SOURCE_CHANGED");
            result.add(snippet(row,hit.part().number()));
        }
        return List.copyOf(result);
    }

    private Source snippet(Row row,int number) {
        if (!available(row)) throw conflict("SOURCE_CHANGED");
        var part=documents.snippet(row.generation(),number);
        if (part==null) throw conflict("SOURCE_CHANGED");
        return new Source(row.id(),row.version(),row.generation(),number,row.name(),row.level(),
                row.number(),part.location(),part.text());
    }

    /** 文件锁按固定次序获取，只锁交付的来源。拿到最后一把锁才读取最终授权，不能使用查询前的时刻。 */
    private Result finish(RequestContext call, Question input, List<Row> before,
                          Map<UUID,Row> ready, Result result) {
        return tx.execute(status -> {
            var account=users.lockForAuthorization(call.actorId());
            if (!account.mayWorkWithFiles()) throw new FileWorkflowException(403,"FORBIDDEN");
            // 数据库使用 ASCII 形式的 UUID。Java 的默认 UUID 比较按有符号整数排序，与撤岗事务顺序不同。
            var ids=result.sources().stream().map(Source::fileId).distinct()
                    .sorted(Comparator.comparing(UUID::toString)).toList();
            for (UUID id:ids) files.findLockedFile(id).orElseThrow(() -> conflict("SOURCE_CHANGED"));
            var after=catalog.scope(call.actorId(),input);
            boolean assisted="HYBRID".equals(result.route());
            if (!before.stream().map(Row::boundary).toList().equals(after.stream().map(Row::boundary).toList())
                    || assisted && (!before.equals(after) || route(input,after)!=null)) throw conflict("SEARCH_SCOPE_CHANGED");
            var current=after.stream().collect(Collectors.toMap(Row::id,r -> r));
            for (var source:result.sources()) {
                var row=current.get(source.fileId());
                if (row==null || !source.generation().equals(row.generation())
                        || !source.equals(snippet(row,source.number()))) throw conflict("SOURCE_CHANGED");
            }
            // 模型超时后回到本机时，原来可搜的批次可能已随撤回许可而被销毁。
            // 此时 Lucene 会跳过缺失的批次；即使一条都没找到，也不能沿用旧的“已搜索”数量。
            // 只检查已计入的候选，不把本次提问之后新加载的其他批次追加入范围。
            if (!assisted) {
                for (Row selected:ready.values()) {
                    Row row=current.get(selected.id());
                    if (row==null || !selected.generation().equals(row.generation()) || !available(row))
                        throw conflict("SEARCH_SCOPE_CHANGED");
                }
            }
            life.record(call,"FILE_SEARCH","SUCCESS",null,null,null,call.actorId(),result.reason());
            for (UUID id:ids) {
                var row=current.get(id);
                life.record(call,"FILE_SEARCH_SOURCE","SUCCESS",id,row.version(),assisted ? row.review():null,
                        call.actorId(),result.route());
            }
            return result;
        });
    }

    /** 每次打开来源都重新核验，不把旧链接解释为同一文件后来的版本。 */
    public Source resolve(RequestContext call, Reference input) {
        try {
            if (input==null || input.fileId()==null || input.versionId()==null || input.generation()==null ||
                    input.number()==null || input.number()<1) throw invalid();
            return tx.execute(status -> {
                var actor=users.lockForAuthorization(call.actorId());
                if (!actor.mayWorkWithFiles()) throw new FileWorkflowException(403,"FORBIDDEN");
                files.findLockedFile(input.fileId()).orElseThrow(SearchCatalog::missing);
                var row=catalog.one(actor.id(),input.fileId());
                if (!input.versionId().equals(row.version()) || !input.generation().equals(row.generation()))
                    throw conflict("SOURCE_CHANGED");
                var source=snippet(row,input.number());
                life.record(call,"FILE_SEARCH_OPEN","SUCCESS",row.id(),row.version(),null,actor.id(),null);
                return source;
            });
        } catch (FileWorkflowException refused) {
            denied(call,"FILE_SEARCH_OPEN",refused);
            throw refused;
        }
    }

    private void denied(RequestContext call,String action,FileWorkflowException failure) {
        // 拒绝日志不抄录客户端任意目标或表单，只保留固定业务码。
        tx.executeWithoutResult(status -> life.record(call,action,"DENIED",null,null,null,call.actorId(),failure.code()));
    }
}

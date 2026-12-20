package com.miyu.backend.ai.campus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.utils.BusinessTime;
import com.miyu.backend.repository.CampusKnowledgeRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 校园资料的事务服务。管理入口负责授权和版本切换，问答入口负责检索前与发布前的会话和版本复核。
 * 业务判定与审计在同一事务内完成，具体 SQL 见 CampusKnowledgeRepository。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class HutbKnowledgeStore {
    public static final String SCOPE = "hutb-public";
    public static final String NAME = "湖南工商大学知识库";
    private final CampusKnowledgeRepository repository;
    private final BusinessTime time;
    private final HutbCorpus corpus;

    HutbKnowledgeStore(CampusKnowledgeRepository repository, BusinessTime time, HutbCorpus corpus) {
        this.repository = repository;
        this.time = time;
        this.corpus = corpus;
    }

    /** 校园库在工作台的两项独立能力。管理资格和成员阅读资格分开判断。 */
    public record Permissions(
            boolean canRead, // 当前账号具备知识库使用权限并已加入该库
            boolean manage // 当前账号可管理语料和成员
    ) {}

    /** 管理员列表的一行，发布或移出时须带上界面看到的版本编号。 */
    public record CatalogItem(
            // 资料与版本的身份
            UUID id, // 校园资料编号，追加版本时保持不变
            UUID versionId, // 当前快照的唯一编号，用于校验管理员查看的版本
            String key, // 导入清单中用于识别同一份资料的稳定标识
            int revision, // 该资料从 1 开始递增的版本序号

            // 目录中展示的当前状态和内容
            String status, // DRAFT 草稿、PUBLISHED 已发布或 REMOVED 已移出
            String title, // 当前版本的资料标题
            String topic, // 当前版本的业务主题
            List<String> review, // 管理端复核提示，不影响实际发布状态
            String checkedOn // 本版来源中最早的核对日期
    ) {}

    /** 管理页可调整的合成账号，仅列出启用的候选账号。 */
    public record Member(
            UUID id, // 被管理账号的编号
            String name, // 账号显示名称
            String memberCode, // 用于核对同名账号
            boolean active, // 是否已加入此知识库，与账号自身的启停状态分开
            boolean useEnabled, // 角色是否授予知识库功能
            boolean menuVisible, // 角色是否勾选此菜单，不作为访问依据
            boolean canRead // 管理页当前快照中能否阅读，访问时仍须重新核对
    ) {}

    /** 管理页一次读取资料和成员状态。 */
    public record Catalog(
            List<CatalogItem> documents, // 当前资料列表，含草稿和已移出的条目
            List<Member> members // 可管理的候选账号及各自的成员资格
    ) {}

    /** 按导入清单的稳定标识统计本次同步结果。 */
    public record Imported(
            int added, // 首次出现并新建草稿的资料数
            int changed, // 内容发生变化并追加版本的资料数
            int unchanged // 摘要一致并沿用原版本的资料数
    ) {}

    /** 成员点击答复中的引用后，返回当前仍可见的指定版本。 */
    public record Detail(
            UUID id, // 引用中的校园资料编号
            UUID versionId, // 已核对仍处于发布状态的版本编号
            int revision, // 详情页展示的版本序号
            HutbCorpus.Document document // 本版完整内容，包括事实和校方出处
    ) {}

    /** 库内使用的版本快照，管理和检索各自只取需要的字段。 */
    record Snapshot(
            // 定位资料及其具体版本
            UUID id, // 跨版本不变的资料编号
            UUID versionId, // 本次查询所见的具体版本编号
            String key, // 导入时用于定位资料的清单标识
            int revision, // 当前版本的递增序号

            // 判断是否可读、内容是否变化
            String status, // 资料的发布状态，只有已发布资料可进入检索
            String digest, // 导入时计算的内容摘要，用于下次同步比较
            HutbCorpus.Document document // 本版本 JSON 还原出的结构化资料
    ) {}

    /** 工作台列出可访问范围时调用。会话有效后分别计算使用和管理能力，二者互不替代。 */
    public Permissions permissions(HutbKnowledge.Subject subject) {
        lockSession(subject);
        return new Permissions(member(subject), administrator(subject));
    }

    /** 管理员查看所有资料状态及可授权账号。缺少管理权限返回 403，不向普通成员展示草稿。 */
    public Catalog catalog(HutbKnowledge.Subject subject) {
        requireAdmin(subject);
        var documents = repository.catalog().stream().map(this::snapshot).map(this::catalogItem).toList();
        // 候选成员限于本机合成员工。不返回企业账号、邮箱和其他个人资料。
        var members = repository.candidates(HutbKnowledgeService.OWNER, HutbKnowledgeService.APPLICANT).stream()
                .map(row -> new Member(row.id(), row.name(), row.memberCode(), row.active(), row.useEnabled(),
                        row.menuVisible(), row.active() && row.useEnabled())).toList();
        return new Catalog(documents, members);
    }

    /** 核对管理员身份后读取预配置清单，整批通过才同步版本。同步计数与成功审计随事务一起提交。 */
    public Imported importCorpus(HutbKnowledge.Subject subject) {
        requireAdmin(subject);
        var imported = synchronize(corpus.read());
        audit(subject, "HUTB_CORPUS_IMPORT", "HUTB_CORPUS_SYNCED", null, null);
        return imported;
    }

    /** 在调用方事务内串行同步已完整校验的清单。网页管理与本机部署共用同一套版本和移出规则。 */
    Imported synchronize(List<HutbCorpus.ImportItem> entries) {
        repository.lockUpdates();
        var existing = repository.heads();
        int added = 0;
        int changed = 0;
        int unchanged = 0;
        // 校验完全部清单才写入。只追加版本，源改动后须重新发布，已移出的源不会恢复。
        for (var entry : entries) {
            var prior = existing.get(entry.key());
            if (prior == null) {
                UUID document = UUID.randomUUID();
                repository.insertDraft(document, entry.key());
                insertVersion(document, 1, entry);
                added++;
            } else if (!prior.digest().equals(entry.digest())) {
                insertVersion(prior.id(), prior.revision() + 1, entry);
                repository.updateRevision(prior.id(), prior.revision() + 1);
                changed++;
            } else {
                unchanged++;
            }
        }
        return new Imported(added, changed, unchanged);
    }

    /** 按管理员选定的版本发布或移出，版本已变返回 409。重复设置同一状态时只读取现状，避免重复记录变更。 */
    public CatalogItem changeStatus(HutbKnowledge.Subject subject, UUID document, UUID expectedVersion, boolean publish) {
        requireAdmin(subject);
        repository.lockUpdates();
        var current = document(document).orElseThrow(HutbKnowledgeStore::notFound);
        // 管理员看到的版本被替换时拒绝旧操作，避免误发布未审阅的新版本。
        if (!current.versionId().equals(expectedVersion)) throw new FileWorkflowException(409, "HUTB_VERSION_CHANGED");
        String status = publish ? "PUBLISHED" : "REMOVED";
        if (!status.equals(current.status())) {
            repository.updateStatus(document, status);
            audit(subject, "HUTB_SOURCE_STATUS", publish ? "HUTB_PUBLISHED" : "HUTB_REMOVED", document, expectedVersion);
        }
        return catalogItem(document(document).orElseThrow(HutbKnowledgeStore::notFound));
    }

    /** 仅处理允许管理的合成账号。新增成员时复核账号仍启用，移除成员后后续检索和答复发布都会重新判断资格。 */
    public void changeMember(HutbKnowledge.Subject subject, UUID account, boolean enabled) {
        requireAdmin(subject);
        if (!account.equals(HutbKnowledgeService.OWNER) && !account.equals(HutbKnowledgeService.APPLICANT)) throw notFound();
        repository.lockUpdates();
        if (enabled) {
            int inserted = repository.addActiveMember(account);
            if (inserted == 0) {
                if (!repository.activeAccount(account)) throw notFound();
                return;
            }
        } else if (repository.removeMember(account) == 0) {
            return;
        }
        // PUT 重试只确认目标状态，只有实际发生的范围变更才产生审计。
        repository.auditMembership(subject.call(), SCOPE, account, enabled, time.now());
    }

    /** 校园检索的读取入口。确认当前成员身份后只读取已发布版本，返回值仅供本轮候选排序。 */
    List<Snapshot> readable(HutbKnowledge.Subject subject) {
        requireRead(subject);
        // 检索拿不到未发布资料的内容、名称和地址，也不会产生一份可跨请求复用的答案。
        return repository.published().stream().map(this::snapshot).toList();
    }

    /** 只在成员浏览目录时排除教师个人档案，避免推荐具体教师，同时保留主动提问时的院系匹配。 */
    public List<HutbKnowledge.Topic> topics(HutbKnowledge.Subject subject) {
        return readable(subject).stream()
                .filter(row -> !HutbFacultyProfile.isProfile(row.document()))
                .map(row -> new HutbKnowledge.Topic(row.document().topic(), row.document().title(),
                        row.document().questions().getFirst(), row.id(), row.versionId()))
                .toList();
    }

    /** 用资料编号和引用版本共同定位。失去成员资格、资料下架或版本已更新时均返回 404。 */
    public Detail detail(HutbKnowledge.Subject subject, UUID document, UUID version) {
        requireRead(subject);
        var current = currentPublished(document, version).orElseThrow(HutbKnowledgeStore::notFound);
        lockSession(subject);
        return new Detail(current.id(), current.versionId(), current.revision(), current.document());
    }

    /** 推理前读取同一当前已发布版本，调用方只向模型提供标题和事实。 */
    Optional<HutbCorpus.Document> generationEvidence(HutbKnowledge.Subject subject, HutbKnowledgeService.Match match) {
        requireRead(subject);
        var selected = match.snapshot();
        return currentPublished(selected.id(), selected.versionId()).map(Snapshot::document);
    }

    /** 外部请求前重新检查会话、成员及本地命中的版本，释放锁后才等待联网结果。 */
    boolean canSearchWeb(HutbKnowledge.Subject subject, HutbKnowledgeService.Match match) {
        requireRead(subject);
        if (match == null) return true;
        var selected = match.snapshot();
        return currentPublished(selected.id(), selected.versionId()).isPresent();
    }

    /** 已取得的公开网页和摘要发布前仍复核当前成员与所选本地版本，审计记录结果码及可用的本地资料与版本号，不保存网页正文。 */
    HutbKnowledge.WebAnswer publishWeb(HutbKnowledge.Subject subject, HutbKnowledgeService.Match match,
                                           HutbKnowledge.WebAnswer web) {
        boolean current = canSearchWeb(subject, match);
        if (!current || web == null) web = new HutbKnowledge.WebAnswer("UNAVAILABLE", "", List.of());
        String reason = switch (web.status()) {
            case "FOUND" -> "HUTB_WEB_FOUND";
            case "ANSWERED" -> "HUTB_WEB_ANSWERED";
            case "SKIPPED" -> "HUTB_WEB_SKIPPED";
            case "NO_OFFICIAL_SOURCE" -> "HUTB_WEB_NO_SOURCE";
            default -> "HUTB_WEB_UNAVAILABLE";
        };
        var source = current && match != null ? match.snapshot() : null;
        audit(subject, "KNOWLEDGE_QUESTION", reason, source == null ? null : source.id(),
                source == null ? null : source.versionId());
        return web;
    }

    /**
     * 问答发布的最后一步。重新核验成员资格和版本，从复核后的资料提取原句，并在同一事务写入审计。
     * 未命中本地资料时可独立展示网页答复。已命中的版本失效时丢弃本轮答复，避免交付旧引用。
     */
    HutbKnowledge.Answer answer(HutbKnowledge.Subject subject, HutbKnowledgeService.Match match,
                                    CampusKnowledgeModel.Selection selection, HutbKnowledge.WebAnswer web) {
        requireRead(subject);
        if (match == null) {
            String reason = web == null ? "KNOWLEDGE_NO_EVIDENCE" : switch (web.status()) {
                case "ANSWERED" -> "HUTB_WEB_ANSWERED";
                case "FOUND" -> "HUTB_WEB_FOUND";
                default -> "KNOWLEDGE_NO_EVIDENCE";
            };
            return empty(subject, reason, web);
        }
        var selected = match.snapshot();
        var current = currentPublished(selected.id(), selected.versionId());
        // 此处重新锁定发布状态和版本。换版或撤下发生在搜索期间时，答复与引用一并丢弃。
        lockSession(subject);
        if (current.isEmpty()) return empty(subject, "KNOWLEDGE_SOURCE_CHANGED", null);
        var verified = current.orElseThrow();
        var facts = verified.document().facts();
        String generation = selection == null ? "DISABLED" : selection.state();
        if (selection != null && !selection.indices().isEmpty()) {
            // 从复核后的原句选择条目。模型输出和本机回退都使用同一资料版本。
            facts = selection.indices().stream().map(index -> verified.document().facts().get(index - 1)).toList();
        }
        audit(subject, "KNOWLEDGE_QUESTION", "KNOWLEDGE_ANSWERED", verified.id(), verified.versionId());
        var dates = verified.document().sources().stream().map(HutbCorpus.Source::published).distinct().toList();
        var citation = new HutbKnowledge.Citation(verified.id(), verified.versionId(), verified.document().title(),
                dates.size() == 1 ? dates.getFirst() : null);
        return new HutbKnowledge.Answer(subject.call().requestId(), "EXTRACTIVE", "ANSWERED", match.method().name(),
                generation, facts, List.of(citation), web);
    }

    /** 本地依据不足时仅保留结果码与允许展示的联网结果，不暴露本地候选或模型运行细节。 */
    private HutbKnowledge.Answer empty(HutbKnowledge.Subject subject, String reason, HutbKnowledge.WebAnswer web) {
        audit(subject, "KNOWLEDGE_QUESTION", reason, null, null);
        return new HutbKnowledge.Answer(subject.call().requestId(), "EXTRACTIVE", "INSUFFICIENT_EVIDENCE",
                "NONE", "NOT_RUN", List.of(), List.of(), web);
    }

    private Optional<Snapshot> currentPublished(UUID document, UUID version) {
        return repository.currentPublished(document, version).map(this::snapshot);
    }

    /** 按校园资料编号读取当前快照，未找到时保留空结果，由调用者决定如何反馈。 */
    private Optional<Snapshot> document(UUID document) {
        return repository.document(document).map(this::snapshot);
    }

    /** 校验和解析在原业务事务内完成。损坏的资料会中止当前操作，避免被当作可信来源。 */
    private Snapshot snapshot(CampusKnowledgeRepository.Version row) {
        return new Snapshot(row.id(), row.versionId(), row.key(), row.revision(), row.status(), row.digest(),
                corpus.snapshot(row.snapshot()));
    }

    private CatalogItem catalogItem(Snapshot snapshot) {
        return new CatalogItem(snapshot.id(), snapshot.versionId(), snapshot.key(), snapshot.revision(), snapshot.status(),
                snapshot.document().title(), snapshot.document().topic(),
                HutbReview.flags(snapshot.document(), time.now().plusHours(8).toLocalDate()),
                snapshot.document().sources().stream().map(HutbCorpus.Source::checkedOn).min(String::compareTo).orElse(""));
    }

    /** 同时登记该次修订的摘要与资料快照，以便按版本核对发布依据。 */
    private void insertVersion(UUID document, int revision, HutbCorpus.ImportItem source) {
        repository.insertVersion(document, revision, source.digest(), source.snapshot());
    }

    /** 先锁账号，再按最新时间锁会话。登录已过期、账号停用或已退出时不能发布结果。 */
    private void lockSession(HutbKnowledge.Subject subject) {
        UUID actor = subject.call().actorId();
        if (!repository.lockActiveAccount(actor) || !repository.lockSession(actor, subject.sessionId(), time.now())) {
            throw new FileWorkflowException(401, "UNAUTHENTICATED");
        }
    }

    /** 只记操作、结果和获准的版本编号，不保存问题、来源 URL 或摘取正文。 */
    private void audit(HutbKnowledge.Subject subject, String action, String reason, UUID document, UUID version) {
        repository.audit(subject.call(), SCOPE, action, reason, document, version, time.now());
    }

    /** 管理操作只看当前会话与管理权限，未获授权的已登录用户收到 403。 */
    private void requireAdmin(HutbKnowledge.Subject subject) {
        lockSession(subject);
        if (!administrator(subject)) throw new FileWorkflowException(403, "FORBIDDEN");
    }

    /** 读取须同时具备功能权限和成员资格，缺少任一项都按资料不存在处理。 */
    private void requireRead(HutbKnowledge.Subject subject) {
        lockSession(subject);
        if (!member(subject)) throw notFound();
    }

    private boolean administrator(HutbKnowledge.Subject subject) {
        return repository.hasPermission(subject.call().actorId(), "MANAGE_KNOWLEDGE");
    }

    /** 分别核对角色功能和校园知识库成员资格。锁住成员记录，使同一事务内的判断与并发移除操作有先后顺序。 */
    private boolean member(HutbKnowledge.Subject subject) {
        return repository.hasPermission(subject.call().actorId(), "USE_KNOWLEDGE")
                && repository.lockMember(subject.call().actorId());
    }

    private static FileWorkflowException notFound() { return new FileWorkflowException(404, "NOT_FOUND"); }
}

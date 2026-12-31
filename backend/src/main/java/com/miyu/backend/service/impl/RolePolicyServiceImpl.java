package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.RolePolicyRepository;
import com.miyu.backend.repository.ShareRepository;
import com.miyu.backend.utils.BusinessTime;
import com.miyu.backend.repository.RolePolicyRepository.RoleRow;
import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.service.RolePolicyService;
import com.miyu.backend.service.ShareService;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 管理工作台的配置入口。普通角色可减少或增加功能和菜单，平台管理权及其入口固定保留。 */
@Service
@Profile("mysql & https")
public class RolePolicyServiceImpl implements RolePolicyService {
    private static final String PLATFORM = "SUPER_ADMIN";
    private static final List<Permission> PERMISSIONS = List.of(
            new Permission("MANAGE_FILES", "文件与分享"), new Permission("UPLOAD_FILES", "上传文件"),
            new Permission("REQUEST_ACCESS", "提交访问申请"), new Permission("APPROVE_ACCESS", "审批访问申请"),
            new Permission("VIEW_AUDIT", "查阅审计"), new Permission("EXPORT_AUDIT", "导出审计记录"),
            new Permission("USE_KNOWLEDGE", "使用知识库"),
            new Permission("MANAGE_KNOWLEDGE", "管理知识库"), new Permission("MANAGE_ROLES", "管理角色配置"));
    private static final List<Menu> MENUS = List.of(
            new Menu("FILES", "文件工作台", "MANAGE_FILES"), new Menu("SHARES", "我的分享", "MANAGE_FILES"),
            new Menu("APPROVALS", "审批工作台", "APPROVE_ACCESS"), new Menu("AUDIT_OVERVIEW", "审计概览", "VIEW_AUDIT"),
            new Menu("AUDIT_EVENTS", "事件检索", "VIEW_AUDIT"), new Menu("AUDIT_DENIED", "拒绝事件", "VIEW_AUDIT"),
            new Menu("CAMPUS_KNOWLEDGE", "湖南工商大学知识库", "USE_KNOWLEDGE"),
            new Menu("ROLE_SETTINGS", "角色与权限", "MANAGE_ROLES"));

    private final RolePolicyRepository policies;
    private final ShareService shares;
    private final ShareRepository shareRows;
    private final BusinessTime time;
    private final SearchLifecycle search;

    RolePolicyServiceImpl(RolePolicyRepository policies, ShareService shares, ShareRepository shareRows,
                          BusinessTime time, SearchLifecycle search) {
        this.search = search;
        this.shareRows = shareRows;
        this.time = time;
        this.policies = policies;
        this.shares = shares;
    }

    /** 在同一读取快照内取配置版本和选项，以免管理员打开混合了前后两个版本的表单。 */
    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Catalog catalog(UUID actor) {
        requireManager(actor);
        var rows = policies.roles();
        return new Catalog(rows.stream().map(this::view).toList(), PERMISSIONS, MENUS);
    }

    /** 预览与保存的校验共用允许列表及同一套多角色合并逻辑。 */
    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Impact preview(UUID actor, String code, Update update) {
        requireManager(actor);
        var row = policies.get(code).orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
        validateTarget(row, update);
        return impact(actor, view(row), update).summary();
    }

    private static boolean removesFiles(Role previous, Update next) {
        return previous.permissions().contains("MANAGE_FILES") && !next.permissions().contains("MANAGE_FILES");
    }

    private RoleImpact impact(UUID actor, Role previous, Update next) {
        var now = time.now();
        var ending = removesFiles(previous,next)
                ? new ShareService.RoleClosure(policies.endingShares(previous.code(), now),
                        policies.endingShareReviews(previous.code(), now))
                : new ShareService.RoleClosure(Set.of(), Set.of());
        return RoleImpact.compute(actor, previous, next, policies.otherRoles(previous.code()), ending,
                removesFiles(previous,next) ? policies.endingAi(previous.code(), now) : List.of());
    }

    private void validateTarget(RoleRow row, Update update) {
        String code = row.code();
        if (PLATFORM.equals(code)) throw new FileWorkflowException(403, "FORBIDDEN");
        validate(update);
        if (row.version() != update.version()) throw new FileWorkflowException(409, "ROLE_POLICY_CHANGED");
    }

    /** 以角色、成员、文件、分享的顺序加锁。影响或终止结果有变化时回滚整个配置事务。 */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Role save(RequestContext call, String code, Update update) {
        requireManager(call.actorId());
        var row = policies.lockRole(code).orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
        code = row.code();
        validateTarget(row, update);
        // 比较集合而非前端提交顺序。仅调整顺序不算策略变更，无须增加版本或追加审计。
        Role previous = view(row);
        if (new HashSet<>(previous.permissions()).equals(new HashSet<>(update.permissions()))
                && new HashSet<>(previous.menus()).equals(new HashSet<>(update.menus()))) return previous;

        // 创建分享、发起及批准云端处理都经过账号锁。先固定所有受影响的文件，再复算管理员核对的范围。
        shareRows.lockMembers(code);
        requireManager(call.actorId());
        if (removesFiles(previous,update)) policies.lockAffectedFiles(code,time.now());
        var checked = impact(call.actorId(), previous, update);
        if (!checked.summary().impactKey().equals(update.impactKey())) throw impactChanged();
        long version = row.version() + 1;
        policies.replace(code, update.permissions(), update.menus(), version);
        if (removesFiles(previous,update)) {
            // 一个账号可能持有多个角色。交给分享服务按账号复核所有角色，避免误撤仍有资格的分享。
            if (!shares.terminateAfterRoleChange(call, code).equals(checked.ending())) throw impactChanged();
            closeAi(call,code,checked);
        }
        // 审计保留当时已生效的完整选择，即使后续多次改动，仍能查明该版本授予了哪些能力。
        policies.audit(call, code, version);
        return view(new RoleRow(code, row.name(), version));
    }

    /**
     * 逐份重建本机索引时不复制旧向量及许可。重新取得岗位也只能重新申请。
     * 分享收尾可能耗时，执行前先剔除期间已过期的许可并核对，再逐单确认确实因撤岗而关闭。
     * 如实际范围已变，角色、分享、许可、索引及审计全部回滚，内存清理只在提交后生效。
     */
    private void closeAi(RequestContext call, String code, RoleImpact checked) {
        if (!policies.endingAi(code,time.now()).equals(checked.ai())) throw impactChanged();
        for (var review : checked.ai()) {
            search.invalidate(call,review.file(),"CREATOR_PERMISSION_LOST");
            var current = policies.closedAiIndex(review.id(),time.now()).orElseThrow(RolePolicyServiceImpl::impactChanged);
            if (current.eligible()) search.queue(review.file(),current.version(),current.level());
        }
    }

    private static FileWorkflowException impactChanged() {
        return new FileWorkflowException(409, "ROLE_IMPACT_CHANGED");
    }

    /** 对路径以外的全部选项执行允许列表及依赖校验；勾选菜单永远不会自动增加权限。 */
    public static void validate(Update update) {
        if (update == null || update.version() == null || update.version() < 1
                || !distinctValues(update.permissions(), PERMISSIONS.size()) || !distinctValues(update.menus(), MENUS.size())) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        var permissions = new HashSet<>(update.permissions());
        if (!PERMISSIONS.stream().map(Permission::code).toList().containsAll(permissions) || permissions.contains("MANAGE_ROLES")
                || (permissions.contains("EXPORT_AUDIT") && !permissions.contains("VIEW_AUDIT"))
                || (permissions.contains("MANAGE_KNOWLEDGE") && !permissions.contains("USE_KNOWLEDGE"))
                || (!permissions.contains("MANAGE_FILES")
                    && (permissions.contains("UPLOAD_FILES") || permissions.contains("REQUEST_ACCESS")))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        var eligible = MENUS.stream().filter(m -> permissions.contains(m.permission())).map(Menu::code).toList();
        if (!eligible.containsAll(update.menus())) throw new FileWorkflowException(400, "INVALID_INPUT");
    }

    /** 验证选项集合已提交、长度不超过可选总数且无重复或空白项。允许提交空集合清除旧配置。 */
    private static boolean distinctValues(List<String> values, int maximum) {
        return values != null && values.size() <= maximum && new HashSet<>(values).size() == values.size()
                && values.stream().noneMatch(value -> value == null || value.isBlank());
    }

    /** 按当前角色权限验证操作者的管理资格。没有管理权时一律返回 403。 */
    private void requireManager(UUID account) {
        if (!policies.canManage(account)) throw new FileWorkflowException(403, "FORBIDDEN");
    }

    /** 将角色主记录与该角色的功能、菜单组装为表单数据。平台管理角色固定为只读。 */
    private Role view(RoleRow role) {
        var permissions = policies.permissions(role.code());
        var menus = policies.menus(role.code());
        return new Role(role.code(), role.name(), permissions, menus, role.version(), !PLATFORM.equals(role.code()));
    }
}

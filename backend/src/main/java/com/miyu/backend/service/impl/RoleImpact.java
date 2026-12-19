package com.miyu.backend.service.impl;

import com.miyu.backend.repository.RolePolicyRepository.Contribution;
import com.miyu.backend.service.RolePolicyService.Impact;
import com.miyu.backend.service.RolePolicyService.Role;
import com.miyu.backend.service.RolePolicyService.Update;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 先剔除其他角色已提供的能力，再逐账号计算本次增减。只对外返回统计和核对值。
 * 核对值用于关联管理员刚看过的集合。它不授予任何能力，确认时仍须重新检查资格和业务状态。
 */
record RoleImpact(Impact summary, Set<UUID> ending) {
    private record Coverage(Set<String> permissions, Set<String> menus) {
        Coverage() { this(new HashSet<>(), new HashSet<>()); }
    }

    /** 有序集合避免表单顺序或数据库的返回顺序影响结果。同人数但对象换人仍需重新预览。 */
    static RoleImpact compute(UUID actor, Role previous, Update next, List<Contribution> other, Set<UUID> ending) {
        var members = new TreeMap<String,Coverage>();
        for (var item : other) {
            var coverage = members.computeIfAbsent(item.account(), id -> new Coverage());
            if ("P".equals(item.kind())) coverage.permissions.add(item.value());
            if ("M".equals(item.kind())) coverage.menus.add(item.value());
        }
        var gained = new TreeMap<String,Integer>();
        var lost = new TreeMap<String,Integer>();
        int changed = 0, menus = 0;
        var fingerprint = digest();
        add(fingerprint, actor, previous.code(), previous.version(),
                new TreeSet<>(next.permissions()), new TreeSet<>(next.menus()));
        for (var entry : members.entrySet()) {
            var cover = entry.getValue();
            var plus = difference(next.permissions(),previous.permissions(),cover.permissions);
            var minus = difference(previous.permissions(),next.permissions(),cover.permissions);
            var show = difference(next.menus(),previous.menus(),cover.menus);
            var hide = difference(previous.menus(),next.menus(),cover.menus);
            if (!plus.isEmpty() || !minus.isEmpty()) changed++;
            if (!show.isEmpty() || !hide.isEmpty()) menus++;
            plus.forEach(key -> gained.merge(key,1,Integer::sum));
            minus.forEach(key -> lost.merge(key,1,Integer::sum));
            add(fingerprint, entry.getKey(), plus, minus, show, hide);
        }
        for (var id : new TreeSet<>(ending)) add(fingerprint, id);
        return new RoleImpact(new Impact(members.size(),changed,menus,gained,lost,ending.size(),
                HexFormat.of().formatHex(fingerprint.digest())), ending);
    }

    private static Set<String> difference(List<String> left, List<String> right, Set<String> covered) {
        var delta = new TreeSet<>(left);
        delta.removeAll(right);
        delta.removeAll(covered);
        return delta;
    }

    /** 字段只取服务端编号、配置版本及允许列表内的代码。逐段分隔，任何输入内容都不写到日志。 */
    private static void add(MessageDigest digest, Object... fields) {
        for (var field : fields) {
            digest.update(field.toString().getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0);
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("缺少摘要实现",e); }
    }
}

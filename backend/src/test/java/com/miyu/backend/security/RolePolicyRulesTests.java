package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.service.RolePolicyService;
import com.miyu.backend.service.impl.RolePolicyServiceImpl;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 不依赖数据库的边界用例，验证角色配置依赖、邮箱规则和 BCrypt 的 UTF-8 字节上限。 */
class RolePolicyRulesTests {
    @Test
    void acceptsHiddenMenusButRejectsUnusableMenusAndPlatformGrants() {
        assertThatNoException().isThrownBy(() -> RolePolicyServiceImpl.validate(update(List.of("VIEW_AUDIT"), List.of())));
        assertThatNoException().isThrownBy(() -> RolePolicyServiceImpl.validate(update(List.of(), List.of())));
        for (var invalid : List.of(update(List.of(), List.of("AUDIT_EVENTS")),
                update(List.of("VIEW_AUDIT", "VIEW_AUDIT"), List.of()),
                update(List.of("VIEW_AUDIT"), List.of("AUDIT_EVENTS", "AUDIT_EVENTS")),
                update(List.of("MANAGE_KNOWLEDGE"), List.of()), update(List.of("MANAGE_ROLES"), List.of()),
                update(List.of("UPLOAD_FILES"), List.of()), update(List.of("REQUEST_ACCESS"), List.of()),
                update(List.of("MISSING"), List.of()), update(null, null))) {
            assertThatThrownBy(() -> RolePolicyServiceImpl.validate(invalid)).isInstanceOf(FileWorkflowException.class)
                    .hasMessage("INVALID_INPUT");
        }
    }

    @Test
    void uploadingAndRequestingAreIndependentUnderTheFileWorkspace() {
        for (String action : List.of("UPLOAD_FILES", "REQUEST_ACCESS")) {
            assertThatNoException().isThrownBy(() -> RolePolicyServiceImpl.validate(update(List.of("MANAGE_FILES", action), List.of("FILES"))));
        }
    }

    @Test
    void shortUsernamesHaveAnUnambiguousSyntaxAndDatabaseLength() {
        for (String accepted : List.of("jw", "GL", "a.1_b-c", "0", "a".repeat(100)))
            assertThat(LocalSessions.validUsername(accepted)).isTrue();
        for (String rejected : List.of("", "-js", "sj@hutb.example", "校务", "a b", "a".repeat(101)))
            assertThat(LocalSessions.validUsername(rejected)).isFalse();
    }

    @Test
    void emailAndPasswordRespectFormAndBcryptBoundaries() {
        assertThat(LocalSessions.validEmail("owner+team@miyu.example")).isTrue();
        assertThat(LocalSessions.validEmail("a@b")).isTrue();
        assertThat(LocalSessions.validEmail("a@bad..host")).isFalse();
        assertThat(LocalSessions.validEmail("a@-host.example")).isFalse();
        assertThat(LocalSessions.validEmail("a".repeat(250) + "@miyu.example")).isFalse();
        assertThat(LocalSessions.validPasswordInput("测".repeat(24))).isTrue();
        assertThat(LocalSessions.validPasswordInput("测".repeat(24) + "a")).isFalse();
        assertThat(LocalSessions.validPasswordInput("")).isFalse();
    }

    private static RolePolicyService.Update update(List<String> permissions, List<String> menus) {
        return new RolePolicyService.Update(permissions, menus, 1L);
    }
}

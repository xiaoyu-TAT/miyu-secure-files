package com.miyu.backend.exception;

import com.miyu.backend.config.LocalWebConfiguration;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** 文件工作流的错误响应必须说明真实原因，提供当前账号可以采取的下一步。 */
class FileErrorResponseTests {

    private final LocalResponses responses = new LocalResponses();

    @ParameterizedTest
    @CsvSource({
            "FILE_CONTENT_MISSING, 工作台找不到这份文件的原件。请联系平台管理员恢复原件。",
            "FILE_CONTENT_UNREADABLE, 工作台读取文件原件失败。请联系平台管理员检查文件存储。",
            "FILE_INTEGRITY_FAILED, 文件原件未通过完整性校验。请联系平台管理员核对原件。"
    })
    /** 把不同原件故障映射到对应提示，响应头与错误体必须使用同一追踪号。 */
    void describesEachContentFailureAndReturnsTheSameRequestId(String code, String expectedMessage) {
        var request = new MockHttpServletRequest();
        var response = responses.business(new FileWorkflowException(503, code), request);
        var body = response.getBody();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(body).isNotNull();
        assertThat(body.code()).isEqualTo(code);
        assertThat(body.message()).isEqualTo(expectedMessage);
        assertThat(body.details()).isEmpty();
        assertThat(body.requestId()).isEqualTo(LocalWebConfiguration.trace(request));
        assertThat(response.getHeaders().getFirst("X-Request-Id")).isEqualTo(body.requestId().toString());
    }

    /** 仅当服务端提供可申请动作时展示申请引导，避免误导分享访问者。 */
    @ParameterizedTest
    @ValueSource(strings = {"DOWNLOAD_NOT_GRANTED", "ACL_EXPIRED", "ACL_REVOKED"})
    void directsUsersToApplyOnlyWhenTheWorkflowOffersThatAction(String code) {
        var withApplication = new FileWorkflowException(403, code,
                Map.of("requestablePermissions", List.of("DOWNLOAD")));
        var contactOwner = new FileWorkflowException(403, code);

        assertThat(responses.business(withApplication, new MockHttpServletRequest()).getBody().message())
                .contains("申请");
        assertThat(responses.business(contactOwner, new MockHttpServletRequest()).getBody().message())
                .contains("联系文件所有者").doesNotContain("申请");
    }

    /** 未知异常只给通用提示，既不猜测原因也不回显内部异常。 */
    @Test
    void unexpectedFailureDoesNotReportAnUnverifiedCauseOrExposeExceptionText() {
        var response = responses.unexpected(new IllegalStateException("private-marker"), new MockHttpServletRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.getBody().message()).isEqualTo("服务器处理请求时出错。请联系平台管理员排查。");
        assertThat(response.getBody().details()).isEmpty();
    }
}

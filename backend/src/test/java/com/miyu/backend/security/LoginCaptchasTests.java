package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用测试进程内的时钟和合成答案观察生命周期，浏览器实际拿到的始终只是图片。 */
class LoginCaptchasTests {
    /** 每轮生成的答案都应同时包含字母与数字。 */
    @Test
    void everyGeneratedAnswerContainsBothCharacterTypes() {
        var service = new LoginCaptchas();
        for (int i = 0; i < 256; i++) {
            assertThat(service.newAnswer()).matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{4}");
        }
    }

    /** 确认图片能解码，错误尝试和已用答案都不能重复使用。 */
    @Test
    void imageCanBeDecodedAndWrongOrConsumedCodesCannotBeReused() throws Exception {
        var service = spy(new LoginCaptchas());
        doReturn("N3Q7").when(service).newAnswer();
        var first = service.issue();
        var second = service.issue();
        assertThat(first.challengeId()).isNotEqualTo(second.challengeId());
        assertThat(first.image()).startsWith("data:image/png;base64,");
        byte[] png = Base64.getDecoder().decode(first.image().substring("data:image/png;base64,".length()));
        var image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image.getWidth()).isEqualTo(280);
        assertThat(image.getHeight()).isEqualTo(88);
        assertThat(first.expiresIn()).isEqualTo(120);
        reject(service, first.challengeId(), "N3Q6");
        reject(service, first.challengeId(), "N3Q7");
        service.consume(second.challengeId(), "n3q7");
        reject(service, second.challengeId(), "N3Q7");
        reject(service, null, null);
    }

    /** 到达截止时间立即失效，同时核对不同标签页的挑战相互独立。 */
    @Test
    void expiryIncludesTheDeadlineAndRefreshesRemainIndependentAcrossTabs() {
        var clock = mock(Clock.class);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        when(clock.instant()).thenReturn(start);
        var service = spy(new LoginCaptchas(clock));
        doReturn("N3Q7").when(service).newAnswer();
        var old = service.issue();
        when(clock.instant()).thenReturn(start.plusSeconds(119));
        var fresh = service.issue();
        when(clock.instant()).thenReturn(start.plusSeconds(120));
        reject(service, old.challengeId(), "N3Q7");
        service.consume(fresh.challengeId(), "N3Q7");
    }

    /** 并发提交同一次挑战只能成功消费一次。 */
    @Test
    void concurrentSubmissionsConsumeExactlyOnce() throws Exception {
        var service = spy(new LoginCaptchas());
        doReturn("N3Q7").when(service).newAnswer();
        String id = service.issue().challengeId();
        Callable<Boolean> submit = () -> {
            try { service.consume(id, "N3Q7"); return true; }
            catch (FileWorkflowException rejected) { return false; }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.of(submit, submit));
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(true, false);
        }
    }

    private static void reject(LoginCaptchas service, String id, String answer) {
        assertThatThrownBy(() -> service.consume(id, answer)).isInstanceOfSatisfying(FileWorkflowException.class, error -> {
            assertThat(error.status()).isEqualTo(400);
            assertThat(error.code()).isEqualTo("INVALID_CAPTCHA");
        });
    }
}

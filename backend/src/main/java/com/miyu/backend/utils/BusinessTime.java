package com.miyu.backend.utils;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 授权、审计和文件版本共用 UTC 微秒精度，测试可以注入受控时钟复现过期边界。 */
@Component
@Profile("mysql")
public class BusinessTime {
    private final Clock clock;

    public BusinessTime(ObjectProvider<Clock> clocks) {
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    public LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}

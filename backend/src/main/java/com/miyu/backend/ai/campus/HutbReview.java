package com.miyu.backend.ai.campus;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 根据管理员登记的校方出处给出复核提示。核对日、发文日和学年均不能代替事项实际截止日。 */
final class HutbReview {
    private static final Pattern END = Pattern.compile(
            "(?:截至|截止(?:到|至)?|有效期至|有效至|至|到|~|—)\\s*(20\\d\\d)[年./-](\\d{1,2})[月./-](\\d{1,2})日?(?!\\d)");
    private static final Pattern DIFFERENCE = Pattern.compile("存在冲突|来源冲突|口径冲突|说法不同|不一致|待核对|待确认差异");

    private HutbReview() {}

    /** 同一资料多个出处可能分属不同适用期。保留各项提示，既不猜测失效也不自动改变发布状态。 */
    static List<String> flags(HutbCorpus.Document doc, LocalDate today) {
        var flags = new LinkedHashSet<String>();
        if (doc.factSources() == null && doc.sources().size() > 1) flags.add("CHECK_SOURCES");
        for (var source : doc.sources()) {
            if (DIFFERENCE.matcher(source.uncertainty()).find()) flags.add("CONFLICT");
            var matcher = END.matcher(source.applicable());
            while (matcher.find()) {
                try {
                    var end = LocalDate.of(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                            Integer.parseInt(matcher.group(3)));
                    if (end.isBefore(today)) flags.add("EXPIRED");
                    else if (!end.isAfter(today.plusDays(30))) flags.add("EXPIRING");
                } catch (DateTimeException invalid) {
                    flags.add("CHECK_SOURCES");
                }
            }
        }
        return List.copyOf(flags);
    }
}

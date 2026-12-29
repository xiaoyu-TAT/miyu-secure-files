package com.miyu.backend.security;

import com.miyu.backend.pojo.entity.ShareInterval;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 对照接口契约中的分享创建者资格，验证 ShareAuthority.covered 的区间合并。
 * 仅检查已按起点排序的合成授权历史，不涉及所有者特例、角色、数据库锁或票据。
 * 四个连续微秒内的有限穷举只保证这个输入域，不能推导任意长度历史都正确。
 */
class IntervalCoverageTest {
    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 1, 0, 0);
    private static final List<LocalDateTime> TIMES = List.of(
            START, START.plusNanos(1_000), START.plusNanos(2_000), START.plusNanos(3_000));

    /** 先遍历短历史，失败时给出这个输入域内记录条数最少的一组反例。 */
    @Test
    void exhaustiveHistoriesMatchPointwiseReference() {
        int comparisons = 0;
        for (int length = 0; length <= 3; length++) {
            comparisons += enumerate(new ArrayList<>(), length, 0);
        }
        // 各长度分别有 1、80、4,160、179,200 份历史。每份有 10 对起止时刻和两种分享方式。
        assertEquals(3_668_820, comparisons, "穷举范围发生变化，请复核输入域");
    }

    /**
     * 与仓储 ORDER BY created_at,id 一致，只限制下一条起点不早于上一条。
     * 同起点允许任意次序和重复记录。结束等于起点表示同一微秒撤销。
     * 三个位分别枚举查看、分享和下载，全否表示与这三项均无关的授权。
     */
    private static int enumerate(List<ShareInterval> history, int remaining, int firstStart) {
        if (remaining == 0) return compareAllWindows(history);
        int comparisons = 0;
        for (int from = firstStart; from < TIMES.size(); from++) {
            for (int until = from; until < TIMES.size(); until++) {
                for (int mask = 0; mask < 8; mask++) {
                    history.add(new ShareInterval(TIMES.get(from), TIMES.get(until),
                            (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0));
                    comparisons += enumerate(history, remaining - 1, from);
                    history.removeLast();
                }
            }
        }
        return comparisons;
    }

    /** 分享创建当下也必须具备资格，因此检查窗口两端均包含，允许 since 等于 now。 */
    private static int compareAllWindows(List<ShareInterval> history) {
        int comparisons = 0;
        for (int since = 0; since < TIMES.size(); since++) {
            for (int now = since; now < TIMES.size(); now++) {
                for (boolean download : List.of(false, true)) {
                    boolean expected = pointwise(history, since, now, download);
                    boolean actual = ShareAuthority.covered(history, download, TIMES.get(since), TIMES.get(now));
                    if (expected != actual) {
                        assertEquals(expected, actual, "分享区间反例，起止微秒偏移=[" + since + ", " + now
                                + "]，需要下载=" + download + "，授权历史=" + history);
                    }
                    comparisons++;
                }
            }
        }
        return comparisons;
    }

    /**
     * 独立参照逐微秒重新汇总当前动作，不拼接区间，也不调用生产代码的动作映射。
     * 授权左闭右开，截止瞬间必须有其他来源接续。三个动作可以来自不同记录，
     * 但任何时点缺少必需动作都不能靠后来的授权补救。
     */
    private static boolean pointwise(List<ShareInterval> history, int since, int now, boolean download) {
        for (int index = since; index <= now; index++) {
            var at = TIMES.get(index);
            boolean canView = false, canShare = false, canDownload = false;
            for (var grant : history) {
                if (at.isBefore(grant.from()) || !at.isBefore(grant.until())) continue;
                canView |= grant.view();
                canShare |= grant.share();
                canDownload |= grant.download();
            }
            if (!canView || !canShare || (download && !canDownload)) return false;
        }
        return true;
    }
}

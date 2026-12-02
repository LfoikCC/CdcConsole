package com.cdcplatform.service.bi;

import com.cdcplatform.model.bi.BiCard;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 自动排布：新卡片不能重叠，且要尽量横向铺满一行。 */
class BiCardLayoutTest {

    private static BiCard card(String type, int x, int y, int w, int h) {
        return new BiCard(1L, type, type, 1L, x, y, w, h, Map.of());
    }

    @Test
    void firstCardGoesTopLeft() {
        assertThat(BiCardLayout.place(List.of(), "bar")).containsExactly(0, 0, 6, 8);
    }

    @Test
    void secondCardSitsRightOfFirst() {
        List<BiCard> existing = new ArrayList<>(List.of(card("bar", 0, 0, 6, 8)));
        assertThat(BiCardLayout.place(existing, "bar")).containsExactly(6, 0, 6, 8);
    }

    @Test
    void thirdCardWrapsToNextRow() {
        List<BiCard> existing = new ArrayList<>(List.of(
                card("bar", 0, 0, 6, 8), card("bar", 6, 0, 6, 8)));
        // 第一行已满，落到下方新行
        assertThat(BiCardLayout.place(existing, "bar")).containsExactly(0, 8, 6, 8);
    }

    @Test
    void kpiCardsFillOneRow() {
        List<BiCard> existing = new ArrayList<>();
        int[] first = BiCardLayout.place(existing, "kpi");
        existing.add(card("kpi", first[0], first[1], first[2], first[3]));
        int[] second = BiCardLayout.place(existing, "kpi");
        existing.add(card("kpi", second[0], second[1], second[2], second[3]));
        int[] third = BiCardLayout.place(existing, "kpi");
        existing.add(card("kpi", third[0], third[1], third[2], third[3]));
        int[] fourth = BiCardLayout.place(existing, "kpi");

        assertThat(first).containsExactly(0, 0, 3, 6);
        assertThat(second[0]).isEqualTo(3);
        assertThat(third[0]).isEqualTo(6);
        // 第四张放不下（6+3>12 不成立，但 9+3=12 恰好放得下）
        assertThat(fourth[0]).isEqualTo(9);
        assertThat(fourth[1]).isZero();
    }

    @Test
    void placedCardNeverOverlapsExisting() {
        List<BiCard> existing = new ArrayList<>();
        for (String type : List.of("kpi", "kpi", "bar", "line", "table", "pie", "funnel", "bar")) {
            int[] rect = BiCardLayout.place(existing, type);
            assertThat(BiCardLayout.overlaps(existing, rect[0], rect[1], rect[2], rect[3]))
                    .as("新卡片不能与已有卡片重叠：%s", type)
                    .isFalse();
            assertThat(rect[0] + rect[2]).isLessThanOrEqualTo(BiCardLayout.COLUMNS);
            existing.add(card(type, rect[0], rect[1], rect[2], rect[3]));
        }
    }

    @Test
    void detectsOverlap() {
        List<BiCard> existing = List.of(card("bar", 0, 0, 6, 8));
        assertThat(BiCardLayout.overlaps(existing, 0, 0, 6, 8)).isTrue();
        assertThat(BiCardLayout.overlaps(existing, 6, 0, 6, 8)).isFalse();
        assertThat(BiCardLayout.overlaps(existing, 0, 8, 6, 8)).isFalse();
    }
}

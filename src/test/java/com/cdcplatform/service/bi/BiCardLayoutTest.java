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

    /**
     * 用户反馈的场景：柱图占 0-5，饼图只占 6-8，右边空 3 列。
     * 补齐后两张卡片应当首尾相接铺满 12 列。
     */
    @Test
    void fillRowsStretchesTrailingGap() {
        List<BiCard> cards = List.of(
                card("bar", 0, 0, 6, 8),
                card("pie", 6, 0, 3, 8));

        List<BiCard> filled = BiCardLayout.fillRows(cards);

        int right = 0;
        for (BiCard c : filled) right = Math.max(right, c.x() + c.w());
        assertThat(right).as("整行要铺满 12 列").isEqualTo(BiCardLayout.COLUMNS);
        // 相邻卡片首尾相接，不留缝
        assertThat(filled.get(0).x() + filled.get(0).w()).isEqualTo(filled.get(1).x());
        // 空白按原宽度等比例分配：6:3 分 3 列空白 → 各得 2 和 1
        assertThat(filled.get(0).w()).isEqualTo(8);
        assertThat(filled.get(1).w()).isEqualTo(4);
    }

    /** 余数要分完：空白除不尽时，从左到右每张补 1 列，总宽仍然正好 12。 */
    @Test
    void fillRowsDistributesRemainder() {
        List<BiCard> cards = List.of(
                card("bar", 0, 0, 6, 8),
                card("pie", 6, 0, 4, 8));

        List<BiCard> filled = BiCardLayout.fillRows(cards);

        assertThat(filled.get(0).w() + filled.get(1).w()).isEqualTo(BiCardLayout.COLUMNS);
        assertThat(filled.get(0).x()).isZero();
        assertThat(filled.get(0).x() + filled.get(0).w()).isEqualTo(filled.get(1).x());
        // 6:4 分 2 列 → 1.2 / 0.8 各取整得 1 / 0，余 1 列给最左侧
        assertThat(filled.get(0).w()).isEqualTo(8);
        assertThat(filled.get(1).w()).isEqualTo(4);
    }

    @Test
    void fillRowsLeavesSingleCardAlone() {
        List<BiCard> cards = List.of(card("pie", 0, 0, 4, 8));
        List<BiCard> filled = BiCardLayout.fillRows(cards);
        // 单张卡片不拉伸，避免一张饼图被拉成整行
        assertThat(filled.get(0).w()).isEqualTo(4);
    }

    @Test
    void fillRowsKeepsFullRowsUntouched() {
        List<BiCard> cards = List.of(
                card("bar", 0, 0, 6, 8),
                card("bar", 6, 0, 6, 8));
        List<BiCard> filled = BiCardLayout.fillRows(cards);
        assertThat(filled.get(0).w()).isEqualTo(6);
        assertThat(filled.get(1).x()).isEqualTo(6);
        assertThat(filled.get(1).w()).isEqualTo(6);
    }

    @Test
    void fillRowsHandlesDifferentRows() {
        List<BiCard> cards = List.of(
                card("bar", 0, 0, 6, 8),
                card("pie", 6, 0, 3, 8),
                card("bar", 0, 8, 8, 8),
                card("pie", 8, 8, 2, 8));

        List<BiCard> filled = BiCardLayout.fillRows(cards);

        for (int row = 0; row < 2; row++) {
            int top = row * 8;
            int right = 0;
            for (BiCard c : filled) if (c.y() == top) right = Math.max(right, c.x() + c.w());
            assertThat(right).as("第 %d 行也要铺满", row + 1).isEqualTo(BiCardLayout.COLUMNS);
        }
    }
}

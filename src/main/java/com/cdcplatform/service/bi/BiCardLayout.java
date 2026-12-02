package com.cdcplatform.service.bi;

import com.cdcplatform.model.bi.BiCard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 卡片在 12 列网格里的默认位置。
 *
 * <p>核心原则：<b>位置由后端算，不信模型</b>。模型经常给所有卡片同一个
 * {@code layout{x:0,y:0}}，直接落库就会全部叠在一起。这里按"货架式"排布：
 * 从最后一行继续往右放，放不下就换行，保证新卡片之间、以及新卡片与已有卡片都不重叠。
 *
 * <p>尺寸与前端 {@code biCards.js} 的 CARD_TYPES 保持一致。
 */
public final class BiCardLayout {
    /** 12 列栅格。 */
    public static final int COLUMNS = 12;

    private static final Map<String, int[]> SIZE = Map.ofEntries(
            // 明细表独占一行铺满：字段多的时候 8 列宽会横向滚动，右边还留一块空白
            Map.entry("table", new int[]{12, 8}),
            Map.entry("kpi", new int[]{3, 6}),
            Map.entry("bar", new int[]{6, 8}),
            Map.entry("hbar", new int[]{6, 8}),
            Map.entry("line", new int[]{6, 8}),
            Map.entry("area", new int[]{6, 8}),
            Map.entry("combo", new int[]{6, 8}),
            Map.entry("stack", new int[]{6, 8}),
            Map.entry("scatter", new int[]{6, 8}),
            Map.entry("pie", new int[]{4, 8}),
            Map.entry("funnel", new int[]{4, 8}),
            Map.entry("text", new int[]{6, 4}));

    private BiCardLayout() { }

    public static int[] sizeOf(String type) {
        return SIZE.getOrDefault(type == null ? "" : type, new int[]{6, 8});
    }

    /**
     * 为一张新卡片找位置：优先贴着最后一行的右侧继续排，放不下就另起一行。
     *
     * <p>返回值 {@code {x, y, w, h}}，保证 {@code x + w <= 12}。
     */
    public static int[] place(List<BiCard> existing, String type) {
        int[] size = sizeOf(type);
        if (existing == null || existing.isEmpty()) {
            return new int[]{0, 0, size[0], size[1]};
        }
        int bottom = 0;
        for (BiCard card : existing) bottom = Math.max(bottom, card.y() + card.h());
        // 最后一行 = 底边正好落在 bottom 的那些卡片；新卡片与它们顶部对齐、右侧续排
        int rowTop = bottom;
        int rowRight = 0;
        for (BiCard card : existing) {
            if (card.y() + card.h() == bottom) {
                rowTop = Math.min(rowTop, card.y());
                rowRight = Math.max(rowRight, card.x() + card.w());
            }
        }
        if (rowRight > 0 && rowRight + size[0] <= COLUMNS) {
            return new int[]{rowRight, rowTop, size[0], size[1]};
        }
        return new int[]{0, bottom, size[0], size[1]};
    }

    /** 兼容旧调用名：追加到已有卡片之后。 */
    public static int[] append(List<BiCard> existing, String type) {
        return place(existing, type);
    }

    /** 位置是否可用：范围合法且不与已有卡片相交。 */
    public static boolean overlaps(List<BiCard> existing, int x, int y, int w, int h) {
        if (existing == null) return false;
        for (BiCard card : existing) {
            if (x < card.x() + card.w() && card.x() < x + w
                    && y < card.y() + card.h() && card.y() < y + h) {
                return true;
            }
        }
        return false;
    }

    /** 显式布局的范围校验。 */
    public static List<String> validateRect(int x, int y, int w, int h) {
        List<String> errors = new ArrayList<>();
        if (x < 0 || y < 0 || w < 1 || w > 12 || h < 1 || h > 40) {
            errors.add("布局超出范围（x 0-11、w 1-12、h 1-40）");
        }
        if (x + w > COLUMNS) errors.add("宽度超出 12 列网格");
        return errors;
    }
}

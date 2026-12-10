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

    /**
     * 把每一行右侧的空白摊给该行的卡片，让整行铺满 12 列。
     *
     * <p>「货架式」排布会留下零头：比如 6 列的柱图后面只塞得下 3 列的饼图，
     * 右边就空 3 列，看起来像没生成完。这里在整批卡片排完之后统一补齐：
     * 空白按各卡片原有宽度等比例分配（宽的多分、窄的少分），余数从最左侧起每张补 1 列。
     *
     * <p>只处理同一行、顶边与底边都一致的卡片；跨行或高度不齐的不动。
     *
     * @param cards 已排好位置的卡片（按任意顺序）
     * @return 与入参同序的新列表；无空白时原样返回
     */
    public static List<BiCard> fillRows(List<BiCard> cards) {
        if (cards == null || cards.isEmpty()) return cards;
        List<BiCard> result = new ArrayList<>(cards);

        // 按 (y, h) 分组：只有完全同高同顶的才算同一行
        Map<String, List<Integer>> rows = new java.util.LinkedHashMap<>();
        for (int i = 0; i < result.size(); i++) {
            BiCard card = result.get(i);
            String key = card.y() + ":" + card.h();
            rows.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
        }

        for (List<Integer> indexes : rows.values()) {
            if (indexes.size() < 2) continue;   // 单张卡片不拉伸，避免一张图被拉成整行
            int right = 0;
            for (int index : indexes) right = Math.max(right, result.get(index).x() + result.get(index).w());
            int gap = COLUMNS - right;
            if (gap <= 0) continue;

            // 按原宽度等比例分配空白，余数从最左侧开始每张多给 1 列
            int totalWidth = 0;
            for (int index : indexes) totalWidth += result.get(index).w();
            int assigned = 0;
            int[] extra = new int[indexes.size()];
            for (int i = 0; i < indexes.size(); i++) {
                int width = result.get(indexes.get(i)).w();
                extra[i] = (int) ((long) gap * width / totalWidth);
                assigned += extra[i];
            }
            for (int i = 0; assigned < gap; i = (i + 1) % indexes.size()) {
                extra[i]++;
                assigned++;
            }

            // 从左到右重新排 x，保证相邻卡片首尾相接
            int cursor = 0;
            List<Integer> ordered = new ArrayList<>(indexes);
            ordered.sort((a, b) -> Integer.compare(result.get(a).x(), result.get(b).x()));
            for (int i = 0; i < ordered.size(); i++) {
                int index = ordered.get(i);
                BiCard card = result.get(index);
                int width = card.w() + extra[indexes.indexOf(index)];
                result.set(index, new BiCard(card.id(), card.type(), card.title(), card.datasetId(),
                        cursor, card.y(), width, card.h(), card.config()));
                cursor += width;
            }
        }
        return result;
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

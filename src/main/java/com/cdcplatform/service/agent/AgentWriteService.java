package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.service.bi.BiCardLayout;
import com.cdcplatform.service.bi.BiCardRules;
import com.cdcplatform.service.bi.BiDashboardService;
import com.cdcplatform.service.dev.DevFlowChainGuard;
import com.cdcplatform.service.dev.DevGraphValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提案确认后的真正写库执行器。
 *
 * <p>看板分支已实现；ETL 分支在 Step 9 补。整个方法在一个事务里，失败即回滚，
 * 提案状态由 {@link AgentProposalService} 负责标记。
 */
@Service
public class AgentWriteService {
    private final BiDashboardService dashboards;
    private final DevFlowRepository flows;
    private final DevGraphValidator validator;
    private final DevFlowChainGuard chains;
    private final ObjectMapper json;

    public AgentWriteService(BiDashboardService dashboards, DevFlowRepository flows,
                             DevGraphValidator validator, DevFlowChainGuard chains,
                             ObjectMapper json) {
        this.dashboards = dashboards;
        this.flows = flows;
        this.validator = validator;
        this.chains = chains;
        this.json = json;
    }

    @Transactional
    public Object execute(AgentProposal proposal, String actor) {
        JsonNode args;
        try {
            args = json.readTree(proposal.argsJson() == null ? "{}" : proposal.argsJson());
        } catch (Exception e) {
            throw new IllegalArgumentException("提案参数无法解析");
        }
        return switch (proposal.kind() == null ? "" : proposal.kind()) {
            case "DASHBOARD_ADD_CARD" -> addCards(args);
            case "DASHBOARD_UPDATE_CARD" -> updateCard(args);
            case "DASHBOARD_CREATE" -> createDashboard(args, actor);
            case "FLOW_CREATE" -> createFlow(args, actor);
            case "FLOW_UPDATE" -> updateFlow(args);
            default -> throw new IllegalArgumentException("未知的提案类型：" + proposal.kind());
        };
    }

    private Object addCards(JsonNode args) {
        long dashboardId = args.path("dashboardId").asLong();
        List<BiCard> incoming = parseCards(args.path("cards"));
        if (incoming.isEmpty()) throw new IllegalArgumentException("提案里没有卡片");
        // 同一轮对话经常生成多个提案：确认第一个后看板版本就 +1 了，
        // 后面几个提案里存的 baseVersion 必然过期。追加语义本身是幂等的，
        // 所以每次都基于「当前最新草稿」重算，而不是死守提案生成时的版本。
        IllegalStateException last = null;
        for (int attempt = 0; attempt < 3; attempt += 1) {
            var detail = dashboards.draft(dashboardId);
            List<BiCard> all = new ArrayList<>(detail.cards());
            List<BiCard> added = new ArrayList<>();
            for (BiCard card : incoming) {
                BiCard placed = placeCard(all, card);
                all.add(placed);
                added.add(placed);
            }
            // 新加的这批卡片排完会把行尾留出零头，统一摊平让整行铺满
            replacePlaced(all, added);
            try {
                var saved = dashboards.saveCards(dashboardId, detail.dashboard().version(), all);
                saveDashboardFilters(dashboardId, args.get("dashboardFilters"));
                return resultOf(dashboardId, saved);
            } catch (IllegalStateException e) {
                last = e;
            }
        }
        throw last == null ? new IllegalStateException("保存失败，请重试") : last;
    }

    private Object updateCard(JsonNode args) {
        long dashboardId = args.path("dashboardId").asLong();
        long cardId = args.path("cardId").asLong();
        BiCard replacement = parseCard(args.path("card"));
        IllegalStateException last = null;
        for (int attempt = 0; attempt < 3; attempt += 1) {
            var detail = dashboards.draft(dashboardId);
            List<BiCard> all = new ArrayList<>();
            boolean found = false;
            for (BiCard card : detail.cards()) {
                if (card.id() != null && card.id() == cardId) {
                    // 保留原 id 与原布局：改内容不该把卡片挪走或缩成 0 宽
                    all.add(new BiCard(cardId, replacement.type(), replacement.title(),
                            replacement.datasetId(), card.x(), card.y(),
                            card.w(), card.h(), replacement.config()));
                    found = true;
                } else {
                    all.add(card);
                }
            }
            if (!found) throw new IllegalArgumentException("卡片不存在：" + cardId);
            try {
                return resultOf(dashboardId,
                        dashboards.saveCards(dashboardId, detail.dashboard().version(), all));
            } catch (IllegalStateException e) {
                last = e;
            }
        }
        throw last == null ? new IllegalStateException("保存失败，请重试") : last;
    }

    private Object createDashboard(JsonNode args, String actor) {
        String name = args.path("name").asText("");
        if (name.isBlank()) throw new IllegalArgumentException("看板名称不能为空");
        String description = args.path("description").asText("");
        Long folderId = args.hasNonNull("folderId") ? args.get("folderId").asLong() : null;
        List<BiCard> incoming = parseCards(args.path("cards"));
        long id = dashboards.create(name, description, actor, folderId);
        if (incoming.isEmpty()) {
            saveDashboardFilters(id, args.get("dashboardFilters"));
            return Map.of("dashboardId", id, "version", 1, "cardIds", List.of());
        }
        List<BiCard> placed = new ArrayList<>();
        for (BiCard card : incoming) placed.add(placeCard(placed, card));
        // 整批排完后把每行行尾的零头摊给该行卡片，避免右侧留白
        placed = BiCardLayout.fillRows(placed);
        var detail = dashboards.draft(id);
        var saved = dashboards.saveCards(id, detail.dashboard().version(), placed);
        saveDashboardFilters(id, args.get("dashboardFilters"));
        return resultOf(id, saved);
    }

    /**
     * 提案里带了看板筛选器就一起落库。
     *
     * <p>筛选器值默认留空，所以落库后卡片仍然全量取数，用户点顶部筛选器选值才生效。
     * 和卡片写在同一个事务里：筛选器不合法就整体回滚，不会留下"卡片加了、筛选器没加"的半成品。
     */
    private void saveDashboardFilters(long dashboardId, JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) return;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> filters = json.convertValue(node, List.class);
        dashboards.saveFilters(dashboardId, filters);
    }

    private List<BiCard> parseCards(JsonNode array) {
        List<BiCard> cards = new ArrayList<>();
        if (array == null || !array.isArray()) return cards;
        for (JsonNode node : array) cards.add(parseCard(node));
        return cards;
    }

    private BiCard parseCard(JsonNode node) {
        String type = node.path("type").asText("bar");
        String title = node.path("title").asText("");
        Long datasetId = node.hasNonNull("datasetId") ? node.get("datasetId").asLong() : null;
        JsonNode layout = node.path("layout");
        @SuppressWarnings("unchecked")
        Map<String, Object> rawConfig = node.has("config") && node.get("config").isObject()
                ? json.convertValue(node.get("config"), Map.class) : Map.of();
        Map<String, Object> config = BiCardRules.normalizeConfig(type, rawConfig);
        return new BiCard(null, type, title, datasetId,
                layout.path("x").asInt(0), layout.path("y").asInt(0),
                layout.path("w").asInt(0), layout.path("h").asInt(0), config);
    }

    /**
     * 把「本次新增的卡片」按 {@link BiCardLayout#fillRows} 补齐后写回 {@code all}。
     *
     * <p>只动本次新增的这批：已有卡片的位置是用户自己摆的，不能被 AI 顺手挪动。
     */
    private void replacePlaced(List<BiCard> all, List<BiCard> added) {
        if (added.size() < 2) return;
        List<BiCard> filled = BiCardLayout.fillRows(added);
        for (int i = 0; i < added.size(); i++) {
            int index = all.indexOf(added.get(i));
            if (index >= 0) all.set(index, filled.get(i));
        }
    }

    /**
     * 写库前的最后一道布局兜底：位置缺失、越界或与已有卡片重叠时，重新排到空位。
     * 模型给的坐标不可信，用户不该为「卡片全叠在一起」手工调整。
     */
    private BiCard placeCard(List<BiCard> existing, BiCard card) {
        boolean usable = card.w() >= 1 && card.h() >= 1
                && BiCardLayout.validateRect(card.x(), card.y(), card.w(), card.h()).isEmpty()
                && !BiCardLayout.overlaps(existing, card.x(), card.y(), card.w(), card.h());
        if (usable) return card;
        int[] rect = BiCardLayout.place(existing, card.type());
        return new BiCard(null, card.type(), card.title(), card.datasetId(),
                rect[0], rect[1], rect[2], rect[3], card.config());
    }

    private Object createFlow(JsonNode args, String actor) {
        String name = args.path("name").asText("");
        if (name.isBlank()) throw new IllegalArgumentException("数据流名称不能为空");
        String description = args.path("description").asText("");
        Long folderId = args.hasNonNull("folderId") ? args.get("folderId").asLong() : null;
        DevGraph graph = parseGraph(args.path("graph"));
        requireValidGraph(graph, null);
        long id = flows.create(name, description, graph, actor, folderId);
        return Map.of("flowId", id);
    }

    private Object updateFlow(JsonNode args) {
        long flowId = args.path("flowId").asLong();
        int baseVersion = args.path("baseVersion").asInt();
        String name = args.path("name").asText("");
        String description = args.path("description").asText("");
        DevGraph graph = parseGraph(args.path("graph"));
        requireValidGraph(graph, flowId);
        if (flows.update(flowId, name, description, graph, baseVersion) != 1) {
            throw new IllegalStateException("数据流已被其他人修改，请让 AI 重新生成");
        }
        return Map.of("flowId", flowId, "version", baseVersion + 1);
    }

    private DevGraph parseGraph(JsonNode node) {
        try {
            return json.convertValue(node, DevGraph.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("图定义无法解析");
        }
    }

    private void requireValidGraph(DevGraph graph, Long flowId) {
        DevGraphValidator.Report report = validator.validate(graph, true);
        var chainProblems = chains.problems(flowId, graph);
        if (!report.valid() || !chainProblems.isEmpty()) {
            throw new IllegalArgumentException("图校验未通过，请重新生成");
        }
    }

    private Map<String, Object> resultOf(long dashboardId, BiDashboardService.SaveResult saved) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dashboardId", dashboardId);
        out.put("version", saved.version());
        out.put("cardIds", saved.cards().stream().map(BiCard::id).toList());
        return out;
    }
}

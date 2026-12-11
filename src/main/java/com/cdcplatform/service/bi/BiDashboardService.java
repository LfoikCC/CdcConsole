package com.cdcplatform.service.bi;

import com.cdcplatform.config.BiProperties;
import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.model.bi.BiDashboard;
import com.cdcplatform.model.bi.BiDashboardFolder;
import com.cdcplatform.repository.BiDashboardRepository;
import com.cdcplatform.repository.DatasetRepository;
import com.cdcplatform.service.bi.BiQueryBuilder.CardConfig;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 看板的业务规则：可见性、布局校验、乐观锁、发布、批量取数。
 *
 * <p>校验一律放在「写库之前」——保存卡片是删光重插，先删后校验会让一次非法保存
 * 把用户已有的卡片全部抹掉。
 */
@Service
public class BiDashboardService {

    public record Detail(BiDashboard dashboard, List<BiCard> cards) {
    }

    public record SaveResult(int version, List<BiCard> cards) {
    }

    /**
     * 单张卡片的取数结果：一张失败不影响整个看板。
     *
     * <p>{@code total} / {@code offset} / {@code hasMore} 只有开了分页的数据表会填，
     * 其余卡片是 -1 / 0 / false（前端据此不画分页条）。
     */
    public record CardData(Long cardId, boolean ok, List<String> columns, List<List<Object>> rows,
                           boolean truncated, long elapsedMs, long total, long offset, boolean hasMore,
                           String error) {

        static CardData blank(Long cardId) {
            return new CardData(cardId, true, List.of(), List.of(), false, 0, -1, 0, false, null);
        }

        static CardData failed(Long cardId, String error) {
            return new CardData(cardId, false, List.of(), List.of(), false, 0, -1, 0, false, error);
        }

        static CardData of(Long cardId, BiQueryService.Result result) {
            return new CardData(cardId, true, result.columns(), result.rows(), result.truncated(),
                    result.elapsedMs(), result.total(), result.offset(), result.hasMore(), null);
        }
    }

    public record DashboardData(long elapsedMs, List<CardData> cards) {
    }

    private static final Set<String> TYPES = Set.of(
            "bar", "hbar", "stack", "line", "area", "combo", "scatter", "pie", "funnel", "table", "kpi", "text");
    /** 数据表卡片最多能放多少列：够铺宽表，又不至于把查询和渲染拖垮。 */
    private static final int MAX_TABLE_FIELDS = 50;
    /** 首页「最近发布 / 最近查看」各显示几个：再多就该去目录里翻了。 */
    private static final int RECENT_LIMIT = 6;
    /** 数据表卡片没配每页行数时的默认值，与前端下拉的默认项一致。 */
    private static final int DEFAULT_PAGE_SIZE = 50;

    /**
     * 卡片取数专用线程池（虚拟线程）。每张卡一条，坏数据源的慢连接只占它自己那条，
     * 不会串行叠加、也不会占用 Tomcat 的请求线程。
     */
    private static final ExecutorService CARD_POOL = Executors.newVirtualThreadPerTaskExecutor();

    private final BiDashboardRepository dashboards;
    private final DatasetRepository datasets;
    private final BiQueryService queryService;
    private final BiProperties props;

    public BiDashboardService(BiDashboardRepository dashboards, DatasetRepository datasets,
                              BiQueryService queryService, BiProperties props) {
        this.dashboards = dashboards;
        this.datasets = datasets;
        this.queryService = queryService;
        this.props = props;
    }

    public List<BiDashboard> list(String q, String status, boolean admin) {
        // 未发布的看板只有管理员看得见，所以发布不是装饰性标记
        return dashboards.dashboards(q, status, !admin, null, false);
    }

    /**
     * 按文件夹列看板。
     *
     * @param folder null/空 = 全部；{@code root} = 只在根目录；数字 = 该文件夹及其所有子文件夹
     */
    public List<BiDashboard> list(String q, String status, boolean admin, String folder) {
        boolean rootOnly = "root".equalsIgnoreCase(folder == null ? "" : folder.trim());
        List<Long> ids = List.of();
        if (!rootOnly && folder != null && !folder.isBlank()) {
            ids = subtree(Long.parseLong(folder.trim()));
        }
        return dashboards.dashboards(q, status, !admin, ids, rootOnly);
    }

    /** 页签计数：与列表同口径（目录 + 关键字），不受状态筛选影响。 */
    public Map<String, Long> counts(String q, boolean admin, String folder) {
        boolean rootOnly = "root".equalsIgnoreCase(folder == null ? "" : folder.trim());
        List<Long> ids = List.of();
        if (!rootOnly && folder != null && !folder.isBlank()) {
            ids = subtree(Long.parseLong(folder.trim()));
        }
        Map<String, Long> byStatus = dashboards.countByStatus(q, !admin, ids, rootOnly);
        long published = byStatus.getOrDefault("PUBLISHED", 0L);
        long draft = admin ? byStatus.getOrDefault("DRAFT", 0L) : 0L;
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("all", published + draft);
        counts.put("published", published);
        counts.put("draft", draft);
        return counts;
    }

    /** 首页三块：最近发布、我最近看的、草稿。 */
    public record Overview(List<BiDashboard> published, List<BiDashboard> viewed, List<BiDashboard> drafts) {
    }

    public Overview overview(boolean admin, String username) {
        List<BiDashboard> published = dashboards.recentPublished(RECENT_LIMIT);
        List<BiDashboard> viewed = dashboards.recentViewed(username, !admin, RECENT_LIMIT);
        List<BiDashboard> drafts = admin
                ? dashboards.dashboards(null, "DRAFT", false, null, false).stream().limit(RECENT_LIMIT).toList()
                : List.of();
        return new Overview(published, viewed, drafts);
    }

    /** 记一次浏览：最近查看只跟「谁看的」有关，别人打开不会顶掉我的列表。 */
    public void recordView(long id, String username) {
        dashboards.dashboard(id);
        dashboards.recordView(id, username);
    }

    // ------------------------------------------------------------- folders

    public List<BiDashboardFolder> folders() {
        return dashboards.folders();
    }

    public long createFolder(String name, Long parentId) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("请填写文件夹名称");
        if (parentId != null) dashboards.folder(parentId);
        return dashboards.createFolder(name.trim(), parentId);
    }

    public void renameFolder(long id, String name) {
        dashboards.folder(id);
        if (name == null || name.isBlank()) throw new IllegalArgumentException("请填写文件夹名称");
        dashboards.renameFolder(id, name.trim());
    }

    /** 删文件夹不删看板：子文件夹和里面的看板都上移到父级。 */
    public void deleteFolder(long id) {
        dashboards.folder(id);
        dashboards.deleteFolder(id);
    }

    public void move(long id, Long folderId) {
        dashboards.dashboard(id);
        if (folderId != null) dashboards.folder(folderId);
        dashboards.moveToFolder(id, folderId);
    }

    /** 这个文件夹连同所有后代的 id：选中父目录时，里层子目录的看板也要出现。 */
    private List<Long> subtree(long root) {
        List<BiDashboardFolder> all = dashboards.folders();
        if (all.stream().noneMatch(folder -> folder.id() == root)) {
            throw new IllegalArgumentException("文件夹 " + root + " 不存在");
        }
        Map<Long, List<Long>> children = new LinkedHashMap<>();
        for (BiDashboardFolder folder : all) {
            if (folder.parentId() != null) {
                children.computeIfAbsent(folder.parentId(), key -> new ArrayList<>()).add(folder.id());
            }
        }
        List<Long> ids = new ArrayList<>();
        List<Long> queue = new ArrayList<>(List.of(root));
        while (!queue.isEmpty()) {
            long id = queue.remove(0);
            ids.add(id);
            queue.addAll(children.getOrDefault(id, List.of()));
        }
        return ids;
    }

    public Detail detail(long id, boolean admin) {
        return detail(id, admin, false);
    }

    /**
     * 看板详情。
     *
     * @param published true = 要「发布页」那份内容（上次发布时冻结的快照）；
     *                  false = 编辑器里的草稿。只读角色永远拿快照——草稿是作者的东西
     */
    public Detail detail(long id, boolean admin, boolean published) {
        BiDashboard dashboard = dashboards.dashboard(id);
        requireVisible(dashboard, admin);
        if (published || !admin) {
            var snapshot = "PUBLISHED".equals(dashboard.status()) ? dashboards.published(id) : null;
            if (snapshot != null) {
                return new Detail(withFilters(dashboard, repairFilterCardIds(snapshot.filters(), snapshot.cards())),
                        snapshot.cards());
            }
            // 老数据没有快照：退回草稿，至少不会把已发布的看板显示成空的
        }
        List<BiCard> cards = dashboards.cards(id);
        return new Detail(withFilters(dashboard, repairFilterCardIds(dashboard.filters(), cards)), cards);
    }

    /**
     * 修掉筛选器里已经失效的「指定卡片」范围。
     *
     * <p>老版本保存看板是「删光重插」，每次调布局卡片都会换一批新 id，筛选器的
     * {@code cardIds} 于是全部指向已删除的行——界面上筛选器还在、值也填了，数字却和
     * 没筛一样。这里按当前卡片列表把不存在的 id 剔掉；剔完为空就退回「同数据集全部卡片」，
     * 宁可筛宽一点，也不要静默不筛。只在读的时候修，不改库里的原配置。
     */
    static List<Map<String, Object>> repairFilterCardIds(List<Map<String, Object>> filters, List<BiCard> cards) {
        if (filters == null || filters.isEmpty()) return filters;
        Set<Long> alive = new HashSet<>();
        if (cards != null) for (BiCard card : cards) if (card.id() != null) alive.add(card.id());
        List<Map<String, Object>> result = new ArrayList<>(filters.size());
        for (Map<String, Object> filter : filters) {
            if (filter == null) continue;
            Map<String, Object> next = filter;
            if ("cards".equals(String.valueOf(filter.get("scope"))) && filter.get("cardIds") instanceof List<?> ids) {
                List<Object> kept = new ArrayList<>();
                for (Object id : ids) {
                    Long value = DashboardFilters.asLong(id);
                    if (value != null && alive.contains(value)) kept.add(id);
                }
                if (kept.size() != ids.size()) {
                    next = new LinkedHashMap<>(filter);
                    if (kept.isEmpty()) {
                        // 全部失效：退回整数据集，并清空 cardIds，让 UI 也显示「全部卡片」
                        next.put("scope", "dataset");
                        next.put("cardIds", List.of());
                    } else {
                        next.put("cardIds", kept);
                    }
                }
            }
            result.add(next);
        }
        return result;
    }

    /** 换一份筛选器，其余字段照抄：发布页的筛选器来自快照，不是草稿。 */
    private static BiDashboard withFilters(BiDashboard dashboard, List<Map<String, Object>> filters) {
        return new BiDashboard(dashboard.id(), dashboard.name(), dashboard.description(), dashboard.status(),
                dashboard.version(), dashboard.createdBy(), dashboard.createdAt(), dashboard.updatedAt(),
                dashboard.publishedAt(), dashboard.cardCount(), dashboard.folderId(),
                filters == null ? List.of() : filters);
    }

    public long create(String name, String description, String actor, Long folderId) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("请填写看板名称");
        }
        if (folderId != null) dashboards.folder(folderId);
        return dashboards.create(name.trim(), description == null ? "" : description.trim(), actor, folderId);
    }

    public void rename(long id, String name, String description) {
        BiDashboard dashboard = dashboards.dashboard(id);
        dashboards.updateMeta(id, name == null || name.isBlank() ? dashboard.name() : name.trim(),
                description == null ? dashboard.description() : description.trim());
    }

    public void delete(long id) {
        dashboards.dashboard(id);
        dashboards.delete(id);
    }

    public BiDashboard publish(long id, boolean published) {
        BiDashboard dashboard = dashboards.dashboard(id);
        List<BiCard> cards = dashboards.cards(id);
        if (published) {
            if (cards.isEmpty()) {
                throw new IllegalStateException("看板还没有卡片，先添加卡片再发布");
            }
            for (BiCard card : cards) {
                if (!"text".equals(card.type()) && card.datasetId() == null) {
                    throw new IllegalStateException("卡片「" + title(card) + "」还没有选择数据集");
                }
            }
            // 发布 = 把当前草稿冻结成快照：之后编辑器再保存卡片，发布页也还是这一份
            dashboards.savePublished(id, cards, dashboard.filters());
        }
        dashboards.setStatus(id, published ? "PUBLISHED" : "DRAFT");
        return dashboards.dashboard(id);
    }

    /**
     * 重置：把草稿恢复成「发布页看到的那一份」。
     *
     * <p>编辑页是自动保存的，所以「撤销到上次发布」只能靠发布快照反向还原。
     * 没发布过的看板没有快照，直接拒绝——前端也会把按钮置灰。
     */
    public BiDashboard resetToPublished(long id) {
        BiDashboard dashboard = dashboards.dashboard(id);
        if (!"PUBLISHED".equals(dashboard.status())) {
            throw new IllegalStateException("看板还没发布过，没有可恢复的内容");
        }
        var snapshot = dashboards.published(id);
        if (snapshot == null) {
            throw new IllegalStateException("没有可恢复的发布内容");
        }
        dashboards.restoreDraft(id, snapshot.cards(), snapshot.filters());
        return dashboards.dashboard(id);
    }

    /** 整看板覆盖保存：版本号对不上就拒绝，避免两个人互相覆盖。 */
    @Transactional
    public SaveResult saveCards(long id, int expectedVersion, List<BiCard> cards) {
        dashboards.dashboard(id);
        if (dashboards.touchVersion(id, expectedVersion) != 1) {
            throw new IllegalStateException("看板已被其他人修改，请刷新后重试");
        }
        List<BiCard> safe = cards == null ? List.of() : cards;
        validateCards(safe);
        List<BiCard> saved = dashboards.replaceCards(id, safe);
        return new SaveResult(expectedVersion + 1, saved);
    }

    /**
     * 保存看板级筛选器：同一数据集的卡片取数时会自动带上这些条件。
     *
     * <p>单独一个入口而不是塞进卡片保存：筛选器改动不该让卡片的乐观锁版本 +1，
     * 否则两个人一个调布局、一个调筛选就会互相顶掉。
     */
    public void saveFilters(long id, List<Map<String, Object>> filters) {
        dashboards.dashboard(id);
        List<Map<String, Object>> safe = filters == null ? List.of() : filters;
        for (Map<String, Object> filter : safe) {
            if (filter.get("datasetId") == null || filter.get("column") == null) {
                throw new IllegalArgumentException("筛选条件缺少数据集或字段");
            }
            if (String.valueOf(filter.get("column")).isBlank()) {
                throw new IllegalArgumentException("筛选条件的字段不能为空");
            }
        }
        dashboards.updateFilters(id, safe);
    }

    /** 一次页面加载把所有卡片的数据取回来：串行执行，一张卡失败不影响其它卡。 */
    public DashboardData data(long id, boolean admin) {
        return data(id, admin, null, false);
    }

    /**
     * 带使用者当前选择的取数。
     *
     * <p>查看页上改筛选器的值不能写回看板定义（那是作者的东西），
     * 所以由前端把当前这份筛选器发过来，只影响这一次查询。
     *
     * @param runtimeFilters 为空表示用看板里存的那份
     */
    public DashboardData data(long id, boolean admin, List<Map<String, Object>> runtimeFilters) {
        return data(id, admin, runtimeFilters, false);
    }

    /**
     * 取数。
     *
     * @param published true = 按发布快照取（查看页），false = 按草稿取（编辑器）
     */
    public DashboardData data(long id, boolean admin, List<Map<String, Object>> runtimeFilters, boolean published) {
        long started = System.currentTimeMillis();
        Detail detail = detail(id, admin, published);
        List<Map<String, Object>> dashboardFilters = runtimeFilters != null
                // 前端回传的运行时筛选器同样可能带着旧卡片 id，一并修
                ? repairFilterCardIds(runtimeFilters, detail.cards())
                : (detail.dashboard().filters() == null ? List.of() : detail.dashboard().filters());

        // 卡片并行取数：以前串行执行，一张卡连不上死数据源要等满超时，N 张卡就叠加 N 倍，
        // 请求线程被长期占住，线程池耗尽后所有页面都卡。现在每张卡独立虚拟线程 + 整板总超时。
        List<BiCard> cards = detail.cards();
        List<CardData> results = new ArrayList<>(cards.size());
        List<CompletableFuture<CardData>> futures = new ArrayList<>(cards.size());
        for (BiCard card : cards) {
            if ("text".equals(card.type()) || card.datasetId() == null) {
                futures.add(CompletableFuture.completedFuture(CardData.blank(card.id())));
            } else {
                futures.add(CompletableFuture.supplyAsync(
                        () -> queryCard(card, dashboardFilters), CARD_POOL));
            }
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(props.getDashboardTimeoutSeconds());
        for (int i = 0; i < futures.size(); i++) {
            CompletableFuture<CardData> future = futures.get(i);
            long remaining = deadline - System.nanoTime();
            //  deadline 已过也要先看这张卡是不是早就查完了：慢卡耗掉的时间不该连累已完成的快卡
            CardData done = future.getNow(null);
            if (done != null) {
                results.add(done);
                continue;
            }
            try {
                results.add(remaining > 0
                        ? future.get(remaining, TimeUnit.NANOSECONDS)
                        : timedOut(cards.get(i), future));
            } catch (TimeoutException e) {
                results.add(timedOut(cards.get(i), future));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                results.add(CardData.failed(cards.get(i).id(), "取数被中断"));
            } catch (Exception e) {
                results.add(CardData.failed(cards.get(i).id(), message(e)));
            }
        }
        return new DashboardData(System.currentTimeMillis() - started, results);
    }

    /** 单卡取数，供并行任务调用；异常在这里就地转成一卡的失败，不影响其它卡。 */
    private CardData queryCard(BiCard card, List<Map<String, Object>> dashboardFilters) {
        try {
            Map<String, Object> config = withDashboardFilters(card, dashboardFilters);
            CardConfig parsed = CardConfig.parse(config);
            return CardData.of(card.id(), paged(card)
                    // 分页的数据表只取第一页：整表几百万行时，首屏没必要全拉回来再切片
                    ? queryService.queryPage(card.datasetId(), parsed, 0, pageSize(card))
                    : queryService.query(card.datasetId(), parsed));
        } catch (RuntimeException e) {
            return CardData.failed(card.id(), message(e));
        }
    }

    private static CardData timedOut(BiCard card, CompletableFuture<?> future) {
        future.cancel(true);
        return CardData.failed(card.id(), "数据源响应超时，已跳过「" + title(card) + "」");
    }

    /**
     * 数据表卡片翻页：一次只取一页。
     *
     * <p>走的是和首屏**完全一样**的配置合并（卡片条件 + 看板筛选器 + 发布快照），
     * 所以翻到第 N 页看到的行与首屏同一个口径；有维度和汇总时，翻页翻的是
     * {@code GROUP BY} 之后的结果，不会退化成明细行、也不会把一组的数拆开。
     */
    public CardData cardRows(long dashboardId, long cardId, boolean admin, boolean published,
                             List<Map<String, Object>> runtimeFilters, long offset, int limit) {
        Detail detail = detail(dashboardId, admin, published);
        BiCard card = detail.cards().stream()
                .filter(item -> item.id() != null && item.id() == cardId)
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "卡片不存在"));
        if ("text".equals(card.type()) || card.datasetId() == null) {
            return CardData.blank(card.id());
        }
        List<Map<String, Object>> filters = runtimeFilters != null
                ? runtimeFilters
                : (detail.dashboard().filters() == null ? List.of() : detail.dashboard().filters());
        try {
            return CardData.of(card.id(), queryService.queryPage(card.datasetId(),
                    CardConfig.parse(withDashboardFilters(card, filters)), offset, limit));
        } catch (RuntimeException e) {
            return CardData.failed(card.id(), message(e));
        }
    }

    /** 开了分页的数据表：一次只取一页，其余卡片仍然一次取完（图表要全量才能画对）。 */
    private static boolean paged(BiCard card) {
        return "table".equals(card.type()) && Boolean.TRUE.equals(card.config().get("pagination"));
    }

    private static int pageSize(BiCard card) {
        Object raw = card.config().get("pageSize");
        int value = raw instanceof Number number ? number.intValue() : 0;
        if (value <= 0 && raw != null) {
            try {
                value = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                value = 0;
            }
        }
        return value > 0 ? Math.min(value, BiQueryBuilder.MAX_PAGE_SIZE) : DEFAULT_PAGE_SIZE;
    }

    /**
     * 把看板级筛选器并进这张卡的配置：只并命中这张卡的，卡片自己的条件排在前面。
     * 不直接改 card.config()，卡片对象还要原样回给前端。
     */
    private Map<String, Object> withDashboardFilters(BiCard card, List<Map<String, Object>> filters) {
        if (filters.isEmpty()) return card.config();
        List<Object> extra = new ArrayList<>(DashboardFilters.conditions(filters, card.datasetId(), card.id()));
        if (extra.isEmpty()) return card.config();
        Map<String, Object> config = new LinkedHashMap<>(card.config());
        List<Object> merged = new ArrayList<>();
        Object existing = config.get("filters");
        if (existing instanceof List<?> list) merged.addAll(list);
        merged.addAll(extra);
        config.put("filters", merged);
        return config;
    }

    /** 编辑器里显示数据集行数。 */
    public long count(long datasetId) {
        return queryService.count(datasetId);
    }

    /** 编辑器里选筛选值 / 排自定义顺序时，取一列的候选值。 */
    public BiQueryService.ValueList values(long datasetId, String column, int limit) {
        return queryService.values(datasetId, column, limit);
    }

    /** 编辑器里的实时预览：配置还没落库，直接用请求体里的配置取数。 */
    public BiQueryService.Result preview(long datasetId, Map<String, Object> config) {
        return queryService.query(datasetId, CardConfig.parse(config));
    }

    /**
     * 编辑器预览的分页版本：数据表卡片开着分页时，预览也要按页取，
     * 否则「共 N 条」和画布上看到的对不上。
     */
    public BiQueryService.Result preview(long datasetId, Map<String, Object> config, Long offset, Integer limit) {
        CardConfig parsed = CardConfig.parse(config);
        if (offset == null && limit == null) {
            return queryService.query(datasetId, parsed);
        }
        return queryService.queryPage(datasetId, parsed,
                offset == null ? 0 : offset,
                limit == null ? DEFAULT_PAGE_SIZE : limit);
    }

    // ------------------------------------------------------------ internals

    /** 提案用：读草稿版本与卡片（管理员视角、不取发布快照）。 */
    public Detail draft(long dashboardId) {
        return detail(dashboardId, true, false);
    }

    /** 提案/预览用：试算单张卡（只看卡片自身配置），不落库。 */
    public BiQueryService.Result previewCard(long dashboardId, BiCard card) {
        return queryService.query(card.datasetId(), CardConfig.parse(card.config()));
    }

    private void requireVisible(BiDashboard dashboard, boolean admin) {
        if (!admin && !"PUBLISHED".equals(dashboard.status())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "看板尚未发布");
        }
    }

    /** 校验规则统一在 {@link BiCardRules}，这里只补"数据集必须存在"这一条查库检查。 */
    private void validateCards(List<BiCard> cards) {
        if (cards.size() > props.getMaxCardsPerDashboard()) {
            throw new IllegalArgumentException("一个看板最多 " + props.getMaxCardsPerDashboard() + " 张卡片");
        }
        for (BiCard card : cards) {
            String type = BiCardRules.normalizedType(card);
            if (!"text".equals(type) && card.datasetId() != null) {
                datasets.dataset(card.datasetId());
            }
            List<String> errors = BiCardRules.validate(card, null);
            if (!errors.isEmpty()) throw new IllegalArgumentException(errors.get(0));
        }
    }

    private static String title(BiCard card) {
        return card.title() == null || card.title().isBlank() ? card.type() : card.title();
    }

    private static String message(Exception e) {
        String text = e.getMessage();
        return text == null || text.isBlank() ? "查询失败" : text;
    }
}

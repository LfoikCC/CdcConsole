package com.cdcplatform.api;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.PageResult;
import com.cdcplatform.model.agent.AgentModels.AgentModel;
import com.cdcplatform.model.agent.AgentModels.Config;
import com.cdcplatform.model.agent.AgentModels.Conversation;
import com.cdcplatform.repository.AgentRepository;
import com.cdcplatform.service.agent.AgentAttachmentService;
import com.cdcplatform.service.agent.AgentChatService;
import com.cdcplatform.service.agent.AgentModelClient;
import com.cdcplatform.service.agent.AgentPromptBuilder;
import com.cdcplatform.service.agent.AgentStreamRegistry;
import com.cdcplatform.service.agent.AgentToolRegistry;
import com.cdcplatform.service.agent.OpenAiCompatibleClient;
import org.springframework.core.io.PathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 智能体应用接口。所有会话按当前登录用户隔离；配置接口单独限管理员。 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {
    /** 拉模型列表用，独立于对话通道。 */
    private static final HttpClient MODEL_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MODEL_JSON = new ObjectMapper();

    private final AgentRepository repo;
    private final AgentChatService chats;
    private final AgentStreamRegistry streams;
    private final AgentPromptBuilder prompts;
    private final AgentModelClient client;
    private final AgentProperties defaults;
    private final AgentAttachmentService attachments;

    public AgentController(AgentRepository repo, AgentChatService chats, AgentStreamRegistry streams,
                           AgentPromptBuilder prompts, AgentModelClient client, AgentProperties defaults,
                           AgentAttachmentService attachments) {
        this.repo = repo;
        this.chats = chats;
        this.streams = streams;
        this.prompts = prompts;
        this.client = client;
        this.defaults = defaults;
        this.attachments = attachments;
    }

    @GetMapping("/status")
    Map<String, Object> status() {
        Config config = repo.config();
        // CLI 通道不需要 base-url 与 key，只要本机 CLI 已登录即可
        boolean cliMode = config.isCli();
        boolean configured = config.enabled()
                && (cliMode || (notBlank(config.baseUrl()) && notBlank(config.model())));
        String model = cliMode
                ? (notBlank(config.model()) ? config.model() : "CodeBuddy 默认模型")
                : (config.model() == null ? "" : config.model());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", configured);
        result.put("model", model);
        result.put("cliMode", cliMode);
        result.put("searchConfigured", defaults.getSearch().isEnabled());
        return result;
    }

    @GetMapping("/config")
    Object config() { return repo.config().publicView(); }

    // ---------- 多模型配置：列表 / 新增 / 编辑 / 删除 / 启用 ----------

    @GetMapping("/models")
    List<Map<String, Object>> models() {
        return repo.models().stream().map(AgentModel::publicView).toList();
    }

    @PostMapping("/models")
    ResponseEntity<?> createModel(@RequestBody Map<String, Object> body) {
        AgentModel draft = modelFrom(body, null);
        long id = repo.nextId();
        // 第一条自动启用，省得用户新增完还要再点一次
        boolean first = repo.models().isEmpty();
        repo.createModel(new AgentModel(id, draft.name(), draft.type(), draft.baseUrl(), draft.apiKey(),
                draft.model(), draft.command(), first, draft.sortOrder(), draft.contextWindow()));
        if (first) repo.enableModel(id);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(repo.model(id).map(AgentModel::publicView).orElse(Map.of()));
    }

    @PatchMapping("/models/{id}")
    Object updateModel(@PathVariable long id, @RequestBody Map<String, Object> body) {
        AgentModel current = repo.model(id).orElseThrow(() -> new IllegalArgumentException("模型不存在"));
        AgentModel next = modelFrom(body, current);
        repo.updateModel(new AgentModel(id, next.name(), next.type(), next.baseUrl(), next.apiKey(),
                next.model(), next.command(), current.enabled(), next.sortOrder(), next.contextWindow()));
        return repo.model(id).map(AgentModel::publicView).orElse(Map.of());
    }

    @DeleteMapping("/models/{id}")
    ResponseEntity<Void> deleteModel(@PathVariable long id) {
        repo.model(id).orElseThrow(() -> new IllegalArgumentException("模型不存在"));
        repo.deleteModel(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/models/{id}/enable")
    Object enableModel(@PathVariable long id) {
        repo.model(id).orElseThrow(() -> new IllegalArgumentException("模型不存在"));
        repo.enableModel(id);
        return repo.model(id).map(AgentModel::publicView).orElse(Map.of());
    }

    /**
     * 拉取可选模型，供设置页下拉选择，省得手敲模型名。
     *
     * <p>API 类型调标准 {@code GET /models}；CLI 类型从 {@code --help} 里解析它支持的模型清单。
     */
    @PostMapping("/models/discover")
    Map<String, Object> discoverModels(@RequestBody Map<String, Object> body) {
        String type = text(body.get("type"), "api").strip().toLowerCase();
        if ("cli".equals(type)) {
            return Map.of("models", cliModels(text(body.get("command"), "codebuddy").strip()));
        }
        String baseUrl = text(body.get("baseUrl"), "").strip();
        if (baseUrl.isEmpty()) throw new IllegalArgumentException("请先填写服务地址");
        String apiKey = text(body.get("apiKey"), "");
        // 编辑已有模型时密钥留空是常态，这时用库里存的那把
        if (apiKey.isBlank() && body.get("modelId") != null) {
            try {
                long id = Long.parseLong(String.valueOf(body.get("modelId")));
                apiKey = repo.model(id).map(AgentModel::apiKey).orElse("");
            } catch (NumberFormatException ignored) { /* 非法 id 就当没有 */ }
        }
        return Map.of("models", apiModels(baseUrl, apiKey));
    }

    private List<Map<String, String>> apiModels(String baseUrl, String apiKey) {
        String url = baseUrl.replaceAll("/+$", "") + "/models";
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET();
        if (apiKey != null && !apiKey.isBlank()) builder.header("Authorization", "Bearer " + apiKey);
        try {
            HttpResponse<String> response = MODEL_HTTP.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("服务返回 HTTP " + response.statusCode());
            }
            JsonNode root = MODEL_JSON.readTree(response.body());
            List<Map<String, String>> items = new ArrayList<>();
            for (JsonNode node : root.path("data")) {
                String id = node.path("id").asText("");
                if (id.isBlank()) continue;
                Map<String, String> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("ownedBy", node.path("owned_by").asText(""));
                items.add(row);
            }
            items.sort(Comparator.comparing(row -> row.get("id")));
            return items;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new IllegalStateException("获取模型列表失败：" + reason);
        }
    }

    /** CLI 的模型清单硬编码在 --help 里，只能跑一次解析出来。 */
    private List<Map<String, String>> cliModels(String command) {
        List<String> cmd = new ArrayList<>();
        if (System.getProperty("os.name", "").toLowerCase().contains("win")
                && !command.contains(" ") && !command.toLowerCase().endsWith(".exe")) {
            cmd.add("cmd");
            cmd.add("/c");
        }
        cmd.add(command.isBlank() ? "codebuddy" : command);
        cmd.add("--help");
        try {
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(20, TimeUnit.SECONDS)) process.destroyForcibly();
            int start = output.indexOf("Currently supported:");
            if (start < 0) return List.of();
            int open = output.indexOf('(', start);
            int close = output.indexOf(')', open);
            if (open < 0 || close < 0) return List.of();
            List<Map<String, String>> items = new ArrayList<>();
            for (String part : output.substring(open + 1, close).split(",")) {
                String id = part.trim();
                if (id.isEmpty()) continue;
                Map<String, String> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("ownedBy", "codebuddy");
                items.add(row);
            }
            return items;
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new IllegalStateException("无法读取 CodeBuddy CLI 模型列表：" + reason);
        }
    }

    /** 把请求体收敛成一条模型配置；密钥留空表示沿用原值。 */
    private AgentModel modelFrom(Map<String, Object> body, AgentModel current) {
        String name = text(body.get("name"), current == null ? "" : current.name()).strip();
        if (name.isEmpty()) throw new IllegalArgumentException("请填写模型名称");
        String type = text(body.get("type"), current == null ? "api" : current.type()).strip().toLowerCase();
        if (!"api".equals(type) && !"cli".equals(type)) type = "api";

        String apiKey = body.get("apiKey") == null
                ? (current == null ? "" : current.apiKey())
                : String.valueOf(body.get("apiKey"));
        if (apiKey.isBlank() && current != null) apiKey = current.apiKey();

        String baseUrl = text(body.get("baseUrl"), current == null ? "" : current.baseUrl()).strip();
        String model = text(body.get("model"), current == null ? "" : current.model()).strip();
        String command = text(body.get("command"), current == null ? "codebuddy" : current.command()).strip();
        if ("api".equals(type)) {
            if (baseUrl.isEmpty()) throw new IllegalArgumentException("请填写服务地址");
            if (model.isEmpty()) throw new IllegalArgumentException("请填写模型名称");
        } else if (command.isEmpty()) {
            command = "codebuddy";
        }
        int sort = integer(body.get("sortOrder"), current == null ? 0 : current.sortOrder());
        String contextWindow = text(body.get("contextWindow"),
                current == null ? "" : current.contextWindow()).strip();
        return new AgentModel(current == null ? 0 : current.id(), name, type, baseUrl, apiKey, model,
                command, current != null && current.enabled(), sort, contextWindow);
    }

    @PutMapping("/config")
    Object saveConfig(@RequestBody Map<String, Object> body) {
        Config current = repo.config();
        String apiKey = body.get("apiKey") == null ? current.apiKey() : String.valueOf(body.get("apiKey"));
        if (apiKey.isBlank()) apiKey = current.apiKey(); // 留空表示保留原密钥，与邮件设置一致
        Config next = new Config(
                bool(body.get("enabled"), current.enabled()),
                text(body.get("baseUrl"), current.baseUrl()),
                apiKey,
                text(body.get("model"), current.model()),
                integer(body.get("maxTokens"), current.maxTokens()),
                integer(body.get("timeoutSeconds"), current.timeoutSeconds()));
        repo.saveConfig(next);
        return next.publicView();
    }

    @PostMapping("/config/test")
    Map<String, Object> testConfig() {
        Config config = repo.config();
        if (!config.isCli() && (!notBlank(config.baseUrl()) || !notBlank(config.model()))) {
            throw new IllegalStateException("请先填写服务地址与模型名称");
        }
        try {
            client.stream(config, prompts.build(List.of(), "ping"), text -> { }, text -> { });
            return Map.of("ok", true);
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return Map.of("ok", false, "message", message.length() > 300 ? message.substring(0, 300) : message);
        }
    }

    @GetMapping("/conversations")
    PageResult<Conversation> conversations(@RequestParam(required = false) String keyword,
                                           @RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "30") int size,
                                           Authentication authentication) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        long total = repo.countConversations(userId(authentication), keyword);
        List<Conversation> items = repo.conversations(userId(authentication), keyword, safePage, safeSize);
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
        return new PageResult<>(items, total, safePage, safeSize, totalPages);
    }

    /** 浮窗历史：某个页面上下文（d-<看板ID> / general）下的会话，最近的在前面。 */
    @GetMapping("/conversations/by-context")
    List<Conversation> conversationsByContext(@RequestParam String key, Authentication authentication) {
        String contextKey = key == null ? "" : key.strip();
        if (contextKey.isEmpty() || contextKey.length() > 120) return List.of();
        return repo.conversationsByContext(userId(authentication), contextKey, 30);
    }

    @PostMapping("/conversations")
    ResponseEntity<Conversation> create(@RequestBody(required = false) Map<String, String> body,
                                        Authentication authentication) {
        String title = body == null || body.get("title") == null || body.get("title").isBlank()
                ? "新对话" : body.get("title").strip();
        Long folderId = body == null || body.get("folderId") == null ? null : Long.valueOf(body.get("folderId"));
        String contextKey = body == null || body.get("contextKey") == null || body.get("contextKey").isBlank()
                ? null : body.get("contextKey").strip();
        long id = repo.nextId();
        repo.createConversation(id, userId(authentication), title, folderId, contextKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(repo.conversation(id, userId(authentication)).orElseThrow());
    }

    @PatchMapping("/conversations/{id}")
    Conversation rename(@PathVariable long id, @RequestBody Map<String, Object> body,
                        Authentication authentication) {
        chats.requireConversation(id, userId(authentication));
        if (body.get("title") != null) {
            String title = String.valueOf(body.get("title")).strip();
            if (title.isEmpty()) throw new IllegalArgumentException("名称不能为空");
            repo.renameConversation(id, userId(authentication), title.length() > 120 ? title.substring(0, 120) : title);
        }
        if (body.containsKey("folderId")) {
            Object raw = body.get("folderId");
            Long folderId = raw == null ? null : Long.valueOf(String.valueOf(raw));
            if (folderId != null && repo.folder(folderId, userId(authentication)).isEmpty()) {
                throw new IllegalArgumentException("目标项目不存在");
            }
            repo.moveConversation(id, userId(authentication), folderId);
        }
        return repo.conversation(id, userId(authentication)).orElseThrow();
    }

    @GetMapping("/folders")
    List<com.cdcplatform.model.agent.AgentModels.Folder> folders(Authentication authentication) {
        return repo.folders(userId(authentication));
    }

    @PostMapping("/folders")
    ResponseEntity<com.cdcplatform.model.agent.AgentModels.Folder> createFolder(
            @RequestBody Map<String, Object> body, Authentication authentication) {
        String name = body.get("name") == null ? "" : String.valueOf(body.get("name")).strip();
        if (name.isEmpty()) throw new IllegalArgumentException("项目名称不能为空");
        Long parentId = body.get("parentId") == null ? null : Long.valueOf(String.valueOf(body.get("parentId")));
        if (parentId != null && repo.folder(parentId, userId(authentication)).isEmpty()) {
            throw new IllegalArgumentException("上级项目不存在");
        }
        long id = repo.nextId();
        repo.createFolder(id, userId(authentication), name, parentId);
        return ResponseEntity.status(HttpStatus.CREATED).body(repo.folder(id, userId(authentication)).orElseThrow());
    }

    @PutMapping("/folders/{id}")
    com.cdcplatform.model.agent.AgentModels.Folder renameFolder(@PathVariable long id,
            @RequestBody Map<String, String> body, Authentication authentication) {
        String name = body.get("name") == null ? "" : body.get("name").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("项目名称不能为空");
        if (repo.folder(id, userId(authentication)).isEmpty()) throw new IllegalArgumentException("项目不存在");
        repo.renameFolder(id, userId(authentication), name.length() > 120 ? name.substring(0, 120) : name);
        return repo.folder(id, userId(authentication)).orElseThrow();
    }

    @DeleteMapping("/folders/{id}")
    ResponseEntity<Void> deleteFolder(@PathVariable long id, Authentication authentication) {
        if (repo.folder(id, userId(authentication)).isEmpty()) throw new IllegalArgumentException("项目不存在");
        repo.deleteFolder(id, userId(authentication));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/conversations/{id}")
    ResponseEntity<Void> delete(@PathVariable long id, Authentication authentication) {
        chats.requireConversation(id, userId(authentication));
        repo.deleteConversation(id, userId(authentication));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/conversations/{id}/messages")
    Map<String, Object> messages(@PathVariable long id, Authentication authentication) {
        return Map.of("conversation", chats.requireConversation(id, userId(authentication)),
                "messages", repo.messages(id));
    }

    @PostMapping("/conversations/{id}/messages")
    ResponseEntity<AgentChatService.SentMessage> send(@PathVariable long id,
                                                       @RequestBody Map<String, Object> body,
                                                       Authentication authentication) {
        String content = body.get("content") == null ? null : String.valueOf(body.get("content"));
        boolean search = body.get("search") != null && Boolean.parseBoolean(String.valueOf(body.get("search")));
        List<Long> attachmentIds = new ArrayList<>();
        Object raw = body.get("attachments");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item == null) continue;
                try { attachmentIds.add(Long.valueOf(String.valueOf(item))); }
                catch (NumberFormatException ignored) { }
            }
        }
        // 总是带上角色：写权限只认服务端注入的 role，不认前端传的 mode
        var currentUser = user(authentication);
        Long dashboardId = null;
        Long flowId = null;
        String mode = null;
        if (body.get("context") instanceof Map<?, ?> map) {
            try {
                Object value = map.get("dashboardId");
                if (value != null) dashboardId = Long.valueOf(String.valueOf(value));
            } catch (NumberFormatException ignored) { }
            try {
                // ETL 编辑页传入正在编辑的数据流，模型据此直接 get_flow，不必再让用户报 ID
                Object value = map.get("flowId");
                if (value != null) flowId = Long.valueOf(String.valueOf(value));
            } catch (NumberFormatException ignored) { }
            mode = map.get("mode") == null ? null : String.valueOf(map.get("mode"));
        }
        AgentToolRegistry.AgentContext ctx = new AgentToolRegistry.AgentContext(
                currentUser.id(), dashboardId, mode, false, 0L, id,
                currentUser.role(), currentUser.username(), flowId);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(chats.send(userId(authentication), id, content, search, attachmentIds, ctx));
    }

    @PostMapping("/attachments")
    ResponseEntity<com.cdcplatform.model.agent.AgentModels.Attachment> upload(
            @RequestParam("file") MultipartFile file, Authentication authentication) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(attachments.upload(userId(authentication), file));
    }

    @GetMapping("/attachments/{id}/download")
    ResponseEntity<org.springframework.core.io.Resource> download(@PathVariable long id,
                                                                  Authentication authentication) {
        var stored = attachments.require(id, userId(authentication));
        String type = stored.meta().contentType();
        MediaType media = MediaType.APPLICATION_OCTET_STREAM;
        try { if (type != null && !type.isBlank()) media = MediaType.parseMediaType(type); }
        catch (Exception ignored) { }
        String name = stored.meta().name().replace("\"", "").replace("\r", "").replace("\n", "");
        return ResponseEntity.ok()
                .contentType(media)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''"
                        + java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8))
                .body(new PathResource(stored.path()));
    }

    @GetMapping(value = "/messages/{id}/stream", produces = "text/event-stream")
    SseEmitter stream(@PathVariable long id, Authentication authentication) {
        chats.requireMessage(id, userId(authentication));
        return streams.subscribe(id);
    }

    @PostMapping("/messages/{id}/stop")
    ResponseEntity<Void> stop(@PathVariable long id, Authentication authentication) {
        chats.stop(userId(authentication), id);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/messages/{id}/regenerate")
    Map<String, Object> regenerate(@PathVariable long id, Authentication authentication) {
        var currentUser = user(authentication);
        return Map.of("assistantId", chats.regenerate(currentUser.id(), id,
                currentUser.role(), currentUser.username()));
    }

    private static com.cdcplatform.service.ConsoleIdentityService.User user(Authentication authentication) {
        Object principal = authentication == null ? null : authentication.getPrincipal();
        if (principal instanceof com.cdcplatform.service.ConsoleIdentityService.User user) return user;
        throw new IllegalStateException("无法识别当前用户");
    }

    private static long userId(Authentication authentication) {
        return user(authentication).id();
    }

    private static boolean notBlank(String text) { return text != null && !text.isBlank(); }
    private static String text(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value).strip();
    }
    private static boolean bool(Object value, boolean fallback) {
        return value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }
    private static int integer(Object value, int fallback) {
        if (value == null) return fallback;
        try { return Integer.parseInt(String.valueOf(value)); }
        catch (NumberFormatException e) { return fallback; }
    }
}

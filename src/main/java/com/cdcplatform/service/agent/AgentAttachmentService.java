package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Attachment;
import com.cdcplatform.repository.AgentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 智能体附件：文件落盘、元数据入表；图片以 data URL 临时拼进模型请求实现识图，
 * 文本类文件（txt/md/csv/json/html 等）抽取前若干字作为上下文。
 */
@Service
public class AgentAttachmentService {
    private static final Logger log = LoggerFactory.getLogger(AgentAttachmentService.class);
    private static final long MAX_BYTES = 10L * 1024 * 1024;
    private static final int MAX_TEXT_CHARS = 12000;
    private static final Set<String> TEXT_EXT = Set.of(
            "txt", "md", "csv", "json", "html", "htm", "xml", "yaml", "yml", "log", "sql", "js", "ts", "java", "py");
    private static final Set<String> IMAGE_EXT = Set.of("png", "jpg", "jpeg", "gif", "webp", "bmp");

    private final AgentRepository repo;
    private final AgentProperties properties;

    public AgentAttachmentService(AgentRepository repo, AgentProperties properties) {
        this.repo = repo;
        this.properties = properties;
    }

    /** 上传并落盘。文件名只做展示，实际磁盘名用 id，避免路径穿越。 */
    public Attachment upload(long ownerId, MultipartFile file) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("文件内容为空");
        if (file.getSize() > MAX_BYTES) throw new IllegalArgumentException("单个附件不能超过 10MB");
        String name = file.getOriginalFilename() == null ? "attachment" : file.getOriginalFilename();
        name = Path.of(name.replace('\\', '/')).getFileName().toString();
        if (name.length() > 200) name = name.substring(name.length() - 200);

        long id = repo.nextId();
        Path dir = directory().resolve(String.valueOf(ownerId));
        Path target = dir.resolve(String.valueOf(id) + "." + ext(name));
        try {
            Files.createDirectories(dir);
            try (var in = file.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("附件保存失败：" + e.getMessage(), e);
        }
        Attachment item = new Attachment(id, name, file.getContentType(), file.getSize(),
                "/api/agent/attachments/" + id + "/download");
        repo.saveAttachment(item, ownerId, target.toString());
        return item;
    }

    public record StoredFile(Attachment meta, Path path) {}

    /** 校验归属并返回磁盘路径，下载接口用。 */
    public StoredFile require(long id, long ownerId) {
        Attachment meta = repo.attachment(id, ownerId)
                .orElseThrow(() -> new IllegalArgumentException("附件不存在或无权访问"));
        Path path = repo.attachmentPath(id, ownerId).map(Path::of)
                .orElseThrow(() -> new IllegalArgumentException("附件文件不存在"));
        if (!Files.exists(path)) throw new IllegalArgumentException("附件文件已丢失");
        return new StoredFile(meta, path);
    }

    /**
     * 把附件拼成 OpenAI 多模态 content 数组：
     * 第一段是用户文字，图片段是 data URL，文本类文件抽取内容作为追加的 text 段。
     * 任一附件读取失败都跳过，不影响主对话。
     */
    public List<Map<String, Object>> contentParts(String text, List<Long> attachmentIds, long ownerId) {
        List<Map<String, Object>> parts = new ArrayList<>();
        parts.add(Map.of("type", "text", "text", text == null ? "" : text));
        if (attachmentIds == null || attachmentIds.isEmpty()) return parts;
        for (Long id : attachmentIds) {
            if (id == null) continue;
            try {
                StoredFile stored = require(id, ownerId);
                String ext = ext(stored.meta().name());
                byte[] bytes = Files.readAllBytes(stored.path());
                if (IMAGE_EXT.contains(ext)) {
                    String mime = stored.meta().contentType();
                    if (mime == null || !mime.startsWith("image/")) mime = "image/" + ("jpg".equals(ext) ? "jpeg" : ext);
                    parts.add(Map.of("type", "image_url",
                            "image_url", Map.of("url", "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes))));
                } else if (TEXT_EXT.contains(ext)) {
                    String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    if (content.length() > MAX_TEXT_CHARS) content = content.substring(0, MAX_TEXT_CHARS) + "…（内容已截断）";
                    parts.add(Map.of("type", "text", "text",
                            "\n\n--- 附件「" + stored.meta().name() + "」内容 ---\n" + content));
                } else {
                    parts.add(Map.of("type", "text", "text", "\n\n[附件：" + stored.meta().name() + "（" + ext + "，未解析内容）]"));
                }
            } catch (Exception e) {
                log.warn("附件 {} 读取失败，已从模型上下文中跳过：{}", id, e.getMessage());
            }
        }
        return parts;
    }

    private Path directory() {
        String configured = properties.getAttachmentDirectory();
        return Path.of(configured == null || configured.isBlank() ? "./data/agent/attachments" : configured)
                .toAbsolutePath().normalize();
    }

    private static String ext(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot == lower.length() - 1) return "bin";
        String value = lower.substring(dot + 1);
        return value.matches("[a-z0-9]{1,8}") ? value : "bin";
    }
}

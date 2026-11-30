package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Attachment;
import com.cdcplatform.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentAttachmentServiceTest {

    private AgentRepository repo() {
        AgentRepository repo = mock(AgentRepository.class);
        when(repo.nextId()).thenReturn(100L);
        return repo;
    }

    private AgentAttachmentService service(AgentRepository repo, Path dir) {
        AgentProperties properties = new AgentProperties();
        properties.setAttachmentDirectory(dir.toString());
        return new AgentAttachmentService(repo, properties);
    }

    @Test
    void uploadsFileAndRejectsOversized() throws Exception {
        Path dir = Files.createTempDirectory("agent-att-test");
        AgentRepository repo = repo();
        AgentAttachmentService service = service(repo, dir);
        Attachment saved = service.upload(1, new MockMultipartFile(
                "file", "报告.txt", "text/plain", "hello".getBytes()));
        assertEquals(100L, saved.id());
        assertEquals("报告.txt", saved.name());
        assertTrue(Files.exists(dir.resolve("1/100.txt")));
        verify(repo).saveAttachment(eq(saved), eq(1L), anyString());

        MockMultipartFile big = new MockMultipartFile("file", "big.bin", "application/octet-stream",
                new byte[(int) (10L * 1024 * 1024) + 1]);
        assertThrows(IllegalArgumentException.class, () -> service.upload(1, big));
    }

    @Test
    void buildsMultimodalContentWithImageAndText() throws Exception {
        Path dir = Files.createTempDirectory("agent-att-test");
        AgentRepository repo = repo();
        AgentAttachmentService service = service(repo, dir);
        Path image = dir.resolve("1/101.png");
        Files.createDirectories(image.getParent());
        Files.write(image, new byte[]{1, 2, 3});
        Path text = dir.resolve("1/102.txt");
        Files.write(text, "表格内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(repo.attachment(101L, 1L)).thenReturn(Optional.of(
                new Attachment(101L, "图.png", "image/png", 3, "/api/agent/attachments/101/download")));
        when(repo.attachment(102L, 1L)).thenReturn(Optional.of(
                new Attachment(102L, "数据.txt", "text/plain", 12, "/api/agent/attachments/102/download")));
        when(repo.attachmentPath(101L, 1L)).thenReturn(Optional.of(image.toString()));
        when(repo.attachmentPath(102L, 1L)).thenReturn(Optional.of(text.toString()));

        List<Map<String, Object>> parts = service.contentParts("看这张图", List.of(101L, 102L), 1L);
        assertEquals(3, parts.size());
        assertEquals("text", parts.get(0).get("type"));
        assertEquals("看这张图", parts.get(0).get("text"));
        assertEquals("image_url", parts.get(1).get("type"));
        assertTrue(((String) ((Map<?, ?>) parts.get(1).get("image_url")).get("url")).startsWith("data:image/png;base64,"));
        assertEquals("text", parts.get(2).get("type"));
        assertTrue(((String) parts.get(2).get("text")).contains("表格内容"));
    }

    @Test
    void missingAttachmentIsSkippedWithoutBreakingPrompt() {
        AgentRepository repo = repo();
        AgentAttachmentService service = service(repo, Path.of("./data/agent/attachments"));
        when(repo.attachment(anyLong(), anyLong())).thenReturn(Optional.empty());
        List<Map<String, Object>> parts = service.contentParts("你好", List.of(999L), 1L);
        assertEquals(1, parts.size());
        assertEquals("text", parts.get(0).get("type"));
    }
}

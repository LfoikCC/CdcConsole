package com.cdcplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 智能体应用的启动期默认值。
 *
 * <p>运行期以数据库里的 agent_config 为准（设置页可改），这里只作首次启动与环境变量兜底，
 * 这样容器部署时也能只靠环境变量把模型接起来。
 */
@Configuration
@ConfigurationProperties(prefix = "cdc.agent")
public class AgentProperties {
    private boolean enabled = false;
    private String baseUrl = "";
    private String apiKey = "";
    private String model = "";
    private int maxTokens = 2048;
    private int timeoutSeconds = 120;
    private int maxContextMessages = 20;
    private int maxContextChars = 24000;
    /** 附件落盘目录；为空时退回 ./data/agent/attachments。 */
    private String attachmentDirectory = "";

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl == null ? "" : baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model == null ? "" : model; }
    public int getMaxTokens() { return maxTokens; }
    public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public int getMaxContextMessages() { return maxContextMessages; }
    public void setMaxContextMessages(int maxContextMessages) { this.maxContextMessages = maxContextMessages; }
    public int getMaxContextChars() { return maxContextChars; }
    public void setMaxContextChars(int maxContextChars) { this.maxContextChars = maxContextChars; }
    public String getAttachmentDirectory() { return attachmentDirectory; }
    public void setAttachmentDirectory(String attachmentDirectory) {
        this.attachmentDirectory = attachmentDirectory == null ? "" : attachmentDirectory;
    }
}

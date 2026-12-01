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
    /** 联网搜索：双源抓取 + 正文增强，全部有默认值，不配也能跑。 */
    private Search search = new Search();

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
    public Search getSearch() { return search; }
    public void setSearch(Search search) { this.search = search == null ? new Search() : search; }

    /** 联网搜索参数。抓取是增强项，任何一项配错都不该让对话不可用。 */
    public static class Search {
        /** 总开关；关掉后设置页不再显示智能搜索。 */
        private boolean enabled = true;
        /** 合并后交给前端的条数上限。 */
        private int maxResults = 8;
        /** 进提示词的条数上限。 */
        private int promptSources = 6;
        /** 搜索上下文进提示词的字符硬顶。 */
        private int promptChars = 8000;
        /** 双源并行总预算。 */
        private int budgetMs = 5000;
        /** 单个搜索源的请求超时。 */
        private int providerTimeoutMs = 4000;
        /** 是否抓取前几条的正文。 */
        private boolean fetchContent = true;
        private int contentCount = 3;
        private int contentChars = 1500;
        private int contentTimeoutMs = 2500;
        private int cacheTtlSeconds = 600;
        private int cacheMaxEntries = 200;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxResults() { return maxResults; }
        public void setMaxResults(int maxResults) { this.maxResults = maxResults; }
        public int getPromptSources() { return promptSources; }
        public void setPromptSources(int promptSources) { this.promptSources = promptSources; }
        public int getPromptChars() { return promptChars; }
        public void setPromptChars(int promptChars) { this.promptChars = promptChars; }
        public int getBudgetMs() { return budgetMs; }
        public void setBudgetMs(int budgetMs) { this.budgetMs = budgetMs; }
        public int getProviderTimeoutMs() { return providerTimeoutMs; }
        public void setProviderTimeoutMs(int providerTimeoutMs) { this.providerTimeoutMs = providerTimeoutMs; }
        public boolean isFetchContent() { return fetchContent; }
        public void setFetchContent(boolean fetchContent) { this.fetchContent = fetchContent; }
        public int getContentCount() { return contentCount; }
        public void setContentCount(int contentCount) { this.contentCount = contentCount; }
        public int getContentChars() { return contentChars; }
        public void setContentChars(int contentChars) { this.contentChars = contentChars; }
        public int getContentTimeoutMs() { return contentTimeoutMs; }
        public void setContentTimeoutMs(int contentTimeoutMs) { this.contentTimeoutMs = contentTimeoutMs; }
        public int getCacheTtlSeconds() { return cacheTtlSeconds; }
        public void setCacheTtlSeconds(int cacheTtlSeconds) { this.cacheTtlSeconds = cacheTtlSeconds; }
        public int getCacheMaxEntries() { return cacheMaxEntries; }
        public void setCacheMaxEntries(int cacheMaxEntries) { this.cacheMaxEntries = cacheMaxEntries; }
    }
}

package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import com.cdcplatform.model.agent.AgentModels.SearchStatus;

import java.util.List;

/**
 * 一次联网搜索的完整结果。
 *
 * <p>{@code status} 区分「搜到」「没搜到」「搜挂了」，提示词据此决定怎么告诉模型；
 * {@code errors} 保留每个源的失败原因，进日志和 search_json 便于排查。
 */
public record SearchOutcome(String query, List<SearchResult> results, SearchStatus status,
                            List<String> errors, boolean cached) {

    public static SearchOutcome empty(String query, SearchStatus status) {
        return new SearchOutcome(query, List.of(), status, List.of(), false);
    }

    public SearchOutcome asCached() {
        return new SearchOutcome(query, results, status, errors, true);
    }
}

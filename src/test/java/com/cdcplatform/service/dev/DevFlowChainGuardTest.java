package com.cdcplatform.service.dev;

import com.cdcplatform.model.dev.DevFlow;
import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.model.dev.DevGraph.DevNode;
import com.cdcplatform.repository.DevFlowRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 子任务链的守卫：成环、引用不存在、嵌套过深都要在运行前拦掉。
 *
 * <p>不拦的后果是运行时才炸：环会无限递归，引用被删掉则是每次跑都失败。
 */
class DevFlowChainGuardTest {

    private final DevFlowRepository flows = mock(DevFlowRepository.class);
    private final DevFlowChainGuard guard = new DevFlowChainGuard(flows);

    private static DevGraph withSubFlow(long flowId) {
        return new DevGraph(List.of(new DevNode("n1", DevGraphValidator.TYPE_SUB_FLOW, 0, 0, "子任务",
                Map.of("flowId", flowId))), List.of());
    }

    private static DevFlow flow(long id, DevGraph graph) {
        String json = "graph-" + id;
        return new DevFlow(id, "流 " + id, "", "ACTIVE", json, 1, null, null, 0, "admin",
                null, null, null, null, null, null, false, null, null, 0, null, null);
    }

    private void link(long from, long to) {
        DevGraph graph = withSubFlow(to);
        when(flows.flow(from)).thenReturn(flow(from, graph));
        when(flows.parseGraph("graph-" + from)).thenReturn(graph);
    }

    @Test
    void acceptsAGraphWithoutSubFlows() {
        assertThat(guard.problems(1L, DevGraph.empty())).isEmpty();
    }

    @Test
    void rejectsSelfReference() {
        when(flows.flow(1)).thenReturn(flow(1, withSubFlow(1)));
        when(flows.parseGraph("graph-1")).thenReturn(withSubFlow(1));

        assertThat(guard.problems(1L, withSubFlow(1)))
                .singleElement().asString().contains("循环引用").contains("#1 → #1");
    }

    @Test
    void rejectsTwoFlowCycle() {
        link(2, 1);
        when(flows.flow(1)).thenReturn(flow(1, withSubFlow(2)));
        when(flows.parseGraph("graph-1")).thenReturn(withSubFlow(2));

        // 1 → 2 → 1：只查一层发现不了，必须沿引用递归
        assertThat(guard.problems(1L, withSubFlow(2)))
                .singleElement().asString().contains("循环引用").contains("#1 → #2 → #1");
    }

    @Test
    void reportsMissingReferencedFlow() {
        when(flows.flow(99)).thenThrow(new IllegalArgumentException("flow 99 not found"));

        assertThat(guard.problems(1L, withSubFlow(99)))
                .singleElement().asString().contains("#99").contains("不存在");
    }

    @Test
    void stopsAtTheDepthLimit() {
        // 1 → 2 → 3 → 4 → 5 → 6：第 5 层就是上限
        for (long id = 2; id <= 6; id++) {
            DevGraph graph = withSubFlow(id + 1);
            when(flows.flow(id)).thenReturn(flow(id, graph));
            when(flows.parseGraph("graph-" + id)).thenReturn(graph);
        }

        String problem = guard.problems(1L, withSubFlow(2)).stream().findFirst().orElse("");
        assertThat(problem).contains("嵌套超过").contains(String.valueOf(DevFlowChainGuard.MAX_DEPTH));
    }

    @Test
    void requireValidThrowsForTheExecutor() {
        when(flows.flow(1)).thenReturn(flow(1, withSubFlow(1)));
        when(flows.parseGraph("graph-1")).thenReturn(withSubFlow(1));

        assertThatThrownBy(() -> guard.requireValid(1, withSubFlow(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("循环引用");
    }
}

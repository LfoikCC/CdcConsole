package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.repository.AgentProposalRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 提案状态机：权限、并发 CAS、过期、成功/失败。 */
class AgentProposalServiceTest {

    private AgentProposalRepository repo;
    private AgentWriteService writer;
    private AgentProperties props;
    private AgentProposalService service;

    @BeforeEach
    void setUp() {
        repo = Mockito.mock(AgentProposalRepository.class);
        writer = Mockito.mock(AgentWriteService.class);
        props = new AgentProperties();
        service = new AgentProposalService(repo, props, writer, new ObjectMapper());
    }

    private AgentProposal proposal(String status, OffsetDateTime expires, long ownerId) {
        return new AgentProposal(9L, 100L, 7L, ownerId, "propose_add_card", "DASHBOARD_ADD_CARD",
                "DASHBOARD", 42L, 3, "{}", "{}", status, null, null, "admin",
                OffsetDateTime.now(), expires, null, null);
    }

    private static HttpStatus statusOf(Throwable e) {
        return (HttpStatus) ((ResponseStatusException) e).getStatusCode();
    }

    @Test
    void confirmRejectsNonOwner() {
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(
                proposal("PENDING", OffsetDateTime.now().plusMinutes(10), 999L)));
        assertThatThrownBy(() -> service.confirm(9L, 1L, "ADMIN", "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void confirmRejectsNonAdmin() {
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(
                proposal("PENDING", OffsetDateTime.now().plusMinutes(10), 1L)));
        assertThatThrownBy(() -> service.confirm(9L, 1L, "OPERATOR", "op"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void confirmRejectsExpired() {
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(
                proposal("PENDING", OffsetDateTime.now().minusMinutes(1), 1L)));
        assertThatThrownBy(() -> service.confirm(9L, 1L, "ADMIN", "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.GONE));
    }

    @Test
    void confirmConflictWhenClaimLoses() {
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(
                proposal("PENDING", OffsetDateTime.now().plusMinutes(10), 1L)));
        Mockito.when(repo.claim(9L, 1L, "admin")).thenReturn(0);
        assertThatThrownBy(() -> service.confirm(9L, 1L, "ADMIN", "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void confirmSuccessMarksSucceeded() throws Exception {
        AgentProposal pending = proposal("PENDING", OffsetDateTime.now().plusMinutes(10), 1L);
        AgentProposal confirmed = proposal("CONFIRMED", pending.expiresAt(), 1L);
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(pending), Optional.of(confirmed));
        Mockito.when(repo.claim(9L, 1L, "admin")).thenReturn(1);
        Mockito.when(writer.execute(Mockito.any(), Mockito.eq("admin")))
                .thenReturn(Map.of("dashboardId", 42L));

        AgentProposal result = service.confirm(9L, 1L, "ADMIN", "admin");

        assertThat(result.status()).isEqualTo("CONFIRMED");
        Mockito.verify(repo).markSucceeded(Mockito.eq(9L), Mockito.anyString());
    }

    @Test
    void confirmFailureMarksFailedAndRethrows() {
        AgentProposal pending = proposal("PENDING", OffsetDateTime.now().plusMinutes(10), 1L);
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(pending));
        Mockito.when(repo.claim(9L, 1L, "admin")).thenReturn(1);
        Mockito.when(writer.execute(Mockito.any(), Mockito.anyString()))
                .thenThrow(new IllegalStateException("看板已被其他人修改"));

        assertThatThrownBy(() -> service.confirm(9L, 1L, "ADMIN", "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("看板已被其他人修改");
        Mockito.verify(repo).markFailed(9L, "看板已被其他人修改");
    }

    @Test
    void createRejectedWhenWriteDisabled() {
        props.setWriteEnabled(false);
        assertThatThrownBy(() -> service.create(100L, 7L, 1L, "propose_add_card",
                "DASHBOARD_ADD_CARD", "DASHBOARD", 42L, 3, "{}", "{}", "admin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("停用");
    }

    @Test
    void rejectRequiresOwner() {
        Mockito.when(repo.find(9L)).thenReturn(Optional.of(
                proposal("PENDING", OffsetDateTime.now().plusMinutes(10), 999L)));
        assertThatThrownBy(() -> service.reject(9L, 1L, "admin"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(statusOf(e)).isEqualTo(HttpStatus.FORBIDDEN));
    }
}

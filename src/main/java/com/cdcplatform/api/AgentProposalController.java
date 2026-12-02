package com.cdcplatform.api;

import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.service.agent.AgentProposalService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 提案查询与确认。确认是真正的写入口，权限在 service 里按角色校验。 */
@RestController
@RequestMapping("/api/agent/proposals")
public class AgentProposalController {
    private final AgentProposalService proposals;

    public AgentProposalController(AgentProposalService proposals) {
        this.proposals = proposals;
    }

    @GetMapping
    List<AgentProposal> list(@RequestParam long conversationId, Authentication authentication) {
        return proposals.list(conversationId, userId(authentication));
    }

    @GetMapping("/{id}")
    AgentProposal get(@PathVariable long id, Authentication authentication) {
        return proposals.get(id, userId(authentication));
    }

    @PostMapping("/{id}/confirm")
    AgentProposal confirm(@PathVariable long id, Authentication authentication) {
        var user = user(authentication);
        return proposals.confirm(id, user.id(), user.role(), user.username());
    }

    @PostMapping("/{id}/reject")
    AgentProposal reject(@PathVariable long id, Authentication authentication) {
        var user = user(authentication);
        return proposals.reject(id, user.id(), user.username());
    }

    private static com.cdcplatform.service.ConsoleIdentityService.User user(Authentication authentication) {
        Object principal = authentication == null ? null : authentication.getPrincipal();
        if (principal instanceof com.cdcplatform.service.ConsoleIdentityService.User user) return user;
        throw new IllegalStateException("无法识别当前用户");
    }

    private static long userId(Authentication authentication) {
        return user(authentication).id();
    }
}

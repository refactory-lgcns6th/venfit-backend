package com.venfit.backend.chat;

import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Page;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import java.time.LocalDate;
import java.util.Set;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** T-23. 조건과 결과는 U-003과 같다. 필요한 역할이 달라 에이전트별로 받으며, 그 역할의 채팅만 찾는다. */
@RestController
class ChatToolController {

    private static final String PATH = "/tools/v1/sessions";

    private final ChatHistory history;

    ChatToolController(ChatHistory history) {
        this.history = history;
    }

    @ModelAttribute
    ChatHistory.Filter filter(
            @RequestParam(required = false) String itemCode,
            @RequestParam(required = false) String itemName,
            @RequestParam(required = false) String prNo,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to) {
        return new ChatHistory.Filter(itemCode, itemName, prNo, from, to);
    }

    @ToolCallers(value = Agent.REQUESTER, role = Role.REQUESTER)
    @GetMapping(value = PATH, headers = "X-Agent-Id=requester")
    Page<ChatHistory.Summary> forRequester(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @ModelAttribute(binding = false) ChatHistory.Filter filter,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return history.list(user(run, Role.REQUESTER), filter, cursor, limit);
    }

    /** 요청자가 아닌 에이전트는 모두 여기로 와서 도구 앞단이 거른다. */
    @ToolCallers(value = Agent.BUYER, lineOptional = true)
    @GetMapping(PATH)
    Page<ChatHistory.Summary> forBuyer(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @ModelAttribute(binding = false) ChatHistory.Filter filter,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return history.list(user(run, Role.BUYER), filter, cursor, limit);
    }

    private static CurrentUser user(ToolRun run, Role role) {
        return new CurrentUser(run.actor(), Set.of(role));
    }
}

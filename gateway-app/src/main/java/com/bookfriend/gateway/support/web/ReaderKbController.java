package com.bookfriend.gateway.support.web;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportKbService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reader self-service: search published KB articles before opening a ticket and vote helpfulness. */
@RestController
@RequestMapping("/api/kb/articles")
@Tag(name = "Reader Knowledge Base", description = "读者自助：建单前检索知识库文章（关键词打分，不调用模型）")
public class ReaderKbController {

    private final SupportKbService kbService;

    public ReaderKbController(SupportKbService kbService) {
        this.kbService = kbService;
    }

    @GetMapping
    @Operation(summary = "按关键词检索已发布文章（标题 5 分 / 关键词 3 分 / 正文 1 分，最多 3 条）")
    public List<SupportKbService.KbHit> search(
            @AuthenticationPrincipal AuthPrincipal principal, @RequestParam(required = false) String q) {
        return kbService.search(requirePrincipal(principal).userId(), q);
    }

    @PostMapping("/{id}/feedback")
    @Operation(summary = "反馈文章是否有帮助（有帮助率作为自助解决代理指标）")
    public SupportKbService.KbFeedbackView feedback(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody FeedbackRequest request) {
        return kbService.feedback(requirePrincipal(principal).userId(), id, request.helpful());
    }

    /** AUTH-12: never silently degrade to an anonymous actor; the /api chain always authenticates. */
    private static AuthPrincipal requirePrincipal(AuthPrincipal principal) {
        if (principal == null) {
            throw new com.bookfriend.gateway.common.api.ApiException(
                    com.bookfriend.gateway.common.api.ErrorCode.TOKEN_INVALID, "请先登录后使用知识库");
        }
        return principal;
    }

    public record FeedbackRequest(@NotNull Boolean helpful) {}
}

package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.service.QuotaService;
import java.time.LocalDateTime;
import java.util.Locale;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/quota")
public class InternalQuotaController {

    private final QuotaService quota;

    public InternalQuotaController(QuotaService quota) {
        this.quota = quota;
    }

    @PostMapping("/reservations")
    public ReserveResponse reserve(@RequestBody ReserveRequest body) {

        long estimateCredits = body.estimate_credits() == null ? 0 : body.estimate_credits();
        long promptTokens = body.prompt_tokens() == null ? 0 : body.prompt_tokens();
        long maxOutputTokens = body.max_output_tokens() == null ? 0 : body.max_output_tokens();
        Reservation reservation = quota.reserve(body.user_id(), body.session_id(),
                body.client_message_id(), body.job_type(), estimateCredits,
                body.provider(), body.model(), promptTokens, maxOutputTokens);
        return new ReserveResponse(reservation.reservationNo(), reservation.reservedCredits(),
                reservation.expiresAt(), body.provider(), body.model(), promptTokens,
                maxOutputTokens);
    }

    @PostMapping("/reservations/{no}/release")
    public ReleaseResponse release(@PathVariable String no) {
        Reservation reservation = quota.release(no);
        return new ReleaseResponse(reservation.reservationNo(), reservation.status());
    }

    @PostMapping("/reservations/{no}/renew")
    public RenewResponse renew(@PathVariable String no) {
        Reservation reservation = quota.renewLease(no);
        return new RenewResponse(reservation.reservationNo(), reservation.status(),
                reservation.expiresAt());
    }

    @PostMapping("/usages")
    public SettleResponse reportUsage(@RequestBody UsageRequest body) {
        QuotaService.UsageCommand command = new QuotaService.UsageCommand(body.reservation_no(),
                body.outcome() == null ? "" : body.outcome().toUpperCase(Locale.ROOT),
                body.prompt_tokens(), body.completion_tokens(), body.reasoning_tokens(),
                body.cached_tokens(), body.cache_miss_tokens(), body.llm_calls(),
                body.tool_calls(), body.web_calls(), body.job_type(), body.occurred_at(),
                body.provider(), body.model());
        QuotaService.SettleResult result = quota.settle(body.user_id(), command);
        return new SettleResponse(result.reservationNo(), result.status(), result.actualCredits(),
                result.unbilledCredits(), result.charged());
    }

    public record ReserveRequest(long user_id, String session_id, String client_message_id,
                                 String job_type, Long estimate_credits, String provider,
                                 String model, Long prompt_tokens, Long max_output_tokens) {
    }

    public record ReserveResponse(String reservation_no, long reserved_credits,
                                  LocalDateTime expires_at, String provider, String model,
                                  long prompt_tokens, long max_output_tokens) {
    }

    public record ReleaseResponse(String reservation_no, String status) {
    }

    public record RenewResponse(String reservation_no, String status, LocalDateTime expires_at) {
    }

    public record UsageRequest(long user_id, String reservation_no, String outcome,
                               long prompt_tokens, long completion_tokens, long reasoning_tokens,
                               long cached_tokens, long cache_miss_tokens, int llm_calls,
                               int tool_calls, int web_calls, String job_type,
                               LocalDateTime occurred_at, String provider, String model) {
    }

    public record SettleResponse(String reservation_no, String status, long actual_credits,
                                 long unbilled_credits, boolean charged) {
    }
}

package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.mockpay.domain.ReconCallbackItem;
import com.bookfriend.foundation.mockpay.domain.ReconPage;
import com.bookfriend.foundation.mockpay.domain.ReconPaymentItem;
import com.bookfriend.foundation.mockpay.domain.ReconRefundItem;
import com.bookfriend.foundation.mockpay.service.ChannelReconService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/channel/recon")
public class ChannelReconController {

    private final ChannelReconService recon;

    public ChannelReconController(ChannelReconService recon) {
        this.recon = recon;
    }

    @GetMapping("/payments")
    public ReconPage<ReconPaymentItem> payments(
            @RequestParam(defaultValue = "0") long updatedAfterMillis,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit) {
        return recon.reconPayments(updatedAfterMillis, afterId, limit);
    }

    @GetMapping("/refunds")
    public ReconPage<ReconRefundItem> refunds(
            @RequestParam(defaultValue = "0") long updatedAfterMillis,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit) {
        return recon.reconRefunds(updatedAfterMillis, afterId, limit);
    }

    @GetMapping("/callbacks")
    public ReconPage<ReconCallbackItem> callbacks(
            @RequestParam(defaultValue = "0") long updatedAfterMillis,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit) {
        return recon.reconCallbacks(updatedAfterMillis, afterId, limit);
    }
}

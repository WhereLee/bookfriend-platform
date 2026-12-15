package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.mockpay.service.ChannelRefundService;
import com.bookfriend.foundation.mockpay.web.dto.ChannelRefundView;
import com.bookfriend.foundation.mockpay.web.dto.CompleteRefundRequest;
import com.bookfriend.foundation.mockpay.web.dto.CreateRefundRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/channel/refunds")
public class ChannelRefundController {

    private final ChannelRefundService refunds;

    public ChannelRefundController(ChannelRefundService refunds) {
        this.refunds = refunds;
    }

    @PostMapping
    public ResponseEntity<ChannelRefundView> create(@RequestBody CreateRefundRequest request) {
        ChannelRefundService.RefundCreation creation = refunds.create(request);
        HttpStatus status = creation.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(ChannelRefundView.from(creation.refund()));
    }

    @PostMapping("/{channelRefundNo}/complete")
    public ChannelRefundView complete(@PathVariable String channelRefundNo,
                                      @RequestBody CompleteRefundRequest request) {
        return ChannelRefundView.from(refunds.complete(channelRefundNo, request));
    }

    @GetMapping("/{channelRefundNo}")
    public ChannelRefundView get(@PathVariable String channelRefundNo) {
        return ChannelRefundView.from(refunds.get(channelRefundNo));
    }

    @GetMapping("/by-merchant/{merchantRefundNo}")
    public ChannelRefundView getByMerchant(@PathVariable String merchantRefundNo) {
        return ChannelRefundView.from(refunds.getByMerchant(merchantRefundNo));
    }
}

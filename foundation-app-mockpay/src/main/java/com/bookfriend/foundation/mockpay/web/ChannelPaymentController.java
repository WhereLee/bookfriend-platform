package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.mockpay.service.ChannelPaymentService;
import com.bookfriend.foundation.mockpay.web.dto.ChannelPaymentView;
import com.bookfriend.foundation.mockpay.web.dto.ConfirmPaymentRequest;
import com.bookfriend.foundation.mockpay.web.dto.CreatePaymentRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/channel/payments")
public class ChannelPaymentController {

    private final ChannelPaymentService payments;

    public ChannelPaymentController(ChannelPaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    public ResponseEntity<ChannelPaymentView> create(@RequestBody CreatePaymentRequest request) {
        ChannelPaymentService.PaymentCreation creation = payments.create(request);
        HttpStatus status = creation.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(ChannelPaymentView.from(creation.payment()));
    }

    @PostMapping("/{channelPaymentNo}/confirm")
    public ChannelPaymentView confirm(@PathVariable String channelPaymentNo,
                                      @RequestBody ConfirmPaymentRequest request) {
        return ChannelPaymentView.from(payments.confirm(channelPaymentNo, request).payment());
    }

    @GetMapping("/{channelPaymentNo}")
    public ChannelPaymentView get(@PathVariable String channelPaymentNo) {
        return ChannelPaymentView.from(payments.get(channelPaymentNo));
    }

    @GetMapping("/by-merchant/{merchantPaymentNo}")
    public ChannelPaymentView getByMerchant(@PathVariable String merchantPaymentNo) {
        return ChannelPaymentView.from(payments.getByMerchant(merchantPaymentNo));
    }
}

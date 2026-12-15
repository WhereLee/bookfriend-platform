package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.service.ChannelPaymentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CashierPageController {

    private final ChannelPaymentService payments;

    public CashierPageController(ChannelPaymentService payments) {
        this.payments = payments;
    }

    @GetMapping(value = "/mockpay/cashier/{channelPaymentNo}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> cashier(@PathVariable String channelPaymentNo) {
        ChannelPayment payment = payments.find(channelPaymentNo);
        if (payment == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.TEXT_HTML)
                    .body("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                            + "<title>MOCK 收银台</title></head><body><h1>支付单不存在</h1>"
                            + "</body></html>");
        }
        String html = "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<title>MOCK 支付收银台</title></head><body>"
                + "<h1>MOCK 支付收银台</h1>"
                + "<p>渠道支付单号：" + escape(payment.channelPaymentNo()) + "</p>"
                + "<p>商户支付单号：" + escape(payment.merchantPaymentNo()) + "</p>"
                + "<p>金额（分）：" + payment.amountCents() + "</p>"
                + "<p>状态：" + escape(payment.status().name()) + "</p>"
                + "<p>本页面为只读说明页，确认支付或失败请由商户通过渠道接口 "
                + "POST /channel/payments/" + escape(payment.channelPaymentNo())
                + "/confirm 完成。</p>"
                + "</body></html>";
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(html);
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}

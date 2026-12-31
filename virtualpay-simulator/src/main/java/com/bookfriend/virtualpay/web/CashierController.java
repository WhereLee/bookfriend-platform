package com.bookfriend.virtualpay.web;

import com.bookfriend.virtualpay.service.CashierService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Server-rendered cashier endpoints (browser-facing, guarded by one-time form nonces). */
@RestController
@RequestMapping("/vp/cashier")
public class CashierController {

    private final CashierService cashierService;

    public CashierController(CashierService cashierService) {
        this.cashierService = cashierService;
    }

    @GetMapping(value = "/{tradeNo}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page(@PathVariable String tradeNo) {
        try {
            return html(200, HtmlPages.cashier(cashierService.begin(tradeNo)));
        } catch (VpApiException e) {
            return errorPage(e);
        }
    }

    @PostMapping(value = "/{tradeNo}/pay", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> pay(@PathVariable String tradeNo, @RequestParam MultiValueMap<String, String> form) {
        try {
            boolean signAgreement = form.getFirst("signAgreement") != null;
            CashierService.PayResult result = cashierService.pay(tradeNo, nonce(form), signAgreement);
            String paidMessage = result.agreementNo() == null
                    ? "已完成支付（虚拟支付演示环境），请返回应用查看额度。"
                    : "已完成支付（虚拟支付演示环境），并已开通自动续费（协议号 " + result.agreementNo() + "），可随时在读者页取消。";
            return switch (result.outcome()) {
                case PAID -> html(200, HtmlPages.result("支付成功", paidMessage));
                case ALREADY_PAID -> html(200, HtmlPages.result("交易已支付", "该交易已支付，无需重复操作。"));
                case CANCELLED, ALREADY_CANCELLED -> html(409, HtmlPages.result("交易已关闭", "交易已关闭，请返回应用重新下单。"));
            };
        } catch (VpApiException e) {
            return errorPage(e);
        }
    }

    @PostMapping(value = "/{tradeNo}/cancel", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> cancel(
            @PathVariable String tradeNo, @RequestParam MultiValueMap<String, String> form) {
        try {
            CashierService.CashierOutcome outcome = cashierService.cancel(tradeNo, nonce(form));
            return switch (outcome) {
                case CANCELLED, ALREADY_CANCELLED -> html(200, HtmlPages.result("已取消支付", "交易已关闭，可返回应用重新下单。"));
                case PAID, ALREADY_PAID -> html(409, HtmlPages.result("交易已支付", "该交易已支付，无法取消。"));
            };
        } catch (VpApiException e) {
            return errorPage(e);
        }
    }

    private static String nonce(MultiValueMap<String, String> form) {
        return form.getFirst("nonce");
    }

    private static ResponseEntity<String> errorPage(VpApiException e) {
        return html(e.httpStatus().value(), HtmlPages.result("无法完成操作", e.getMessage()));
    }

    private static ResponseEntity<String> html(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML).body(body);
    }
}

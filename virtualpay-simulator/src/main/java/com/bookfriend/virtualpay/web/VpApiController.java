package com.bookfriend.virtualpay.web;

import com.bookfriend.virtualpay.service.MerchantApiService;
import com.bookfriend.virtualpay.service.RequestAuthenticator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Signed merchant protocol endpoints ({@code /vp/v1/**}); every request is RSA2 verified. */
@RestController
@RequestMapping("/vp/v1")
public class VpApiController {

    private final RequestAuthenticator authenticator;
    private final MerchantApiService merchantApiService;

    public VpApiController(RequestAuthenticator authenticator, MerchantApiService merchantApiService) {
        this.authenticator = authenticator;
        this.merchantApiService = merchantApiService;
    }

    @PostMapping("/trades")
    public ApiResponse createTrade(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.createTrade(request.app(), request.params()));
    }

    @PostMapping("/trades/query")
    public ApiResponse queryTrade(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.queryTrade(request.app(), request.params()));
    }

    @PostMapping("/trades/close")
    public ApiResponse closeTrade(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.closeTrade(request.app(), request.params()));
    }

    @PostMapping("/agreements/debit")
    public ApiResponse debit(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.debit(request.app(), request.params()));
    }

    @PostMapping("/agreements/cancel")
    public ApiResponse cancelAgreement(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.cancelAgreement(request.app(), request.params()));
    }

    @PostMapping("/agreements/query")
    public ApiResponse queryAgreement(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.queryAgreement(request.app(), request.params()));
    }

    @PostMapping("/refunds")
    public ApiResponse refund(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.refund(request.app(), request.params()));
    }

    @PostMapping("/refunds/query")
    public ApiResponse queryRefund(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.queryRefund(request.app(), request.params()));
    }

    @PostMapping("/notify/resend")
    public ApiResponse resendNotify(@RequestBody Map<String, Object> body) {
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(body);
        return ApiResponse.success(merchantApiService.resendNotify(request.app(), request.params()));
    }

    @GetMapping("/bills/{billDate}")
    public ApiResponse bill(@PathVariable String billDate, @RequestParam Map<String, String> query) {
        Map<String, Object> params = new LinkedHashMap<>(query);
        params.put("billDate", billDate);
        RequestAuthenticator.VerifiedRequest request = authenticator.verify(params);
        return ApiResponse.success(merchantApiService.getBill(request.params()));
    }

    /** Uniform response envelope: {@code {code:"SUCCESS", message, data}}. */
    public record ApiResponse(String code, String message, Object data) {
        static ApiResponse success(Object data) {
            return new ApiResponse("SUCCESS", "OK", data);
        }
    }
}

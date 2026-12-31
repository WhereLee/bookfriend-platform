package com.bookfriend.virtualpay.web;

import com.bookfriend.virtualpay.service.CashierService;
import java.util.Locale;

/** Minimal server-rendered cashier pages; every page carries the demo-environment banner. */
public final class HtmlPages {

    private static final String STYLE =
            "body{font-family:system-ui,-apple-system,'Segoe UI',sans-serif;background:#f5f6f8;"
                    + "color:#1f2328;margin:0;padding:32px}.card{max-width:440px;margin:0 auto;background:#fff;border:1px solid "
                    + "#d0d7de;border-radius:10px;padding:24px}.banner{background:#fff8c5;border:1px solid #d4a72c;border-radius:6px;"
                    + "padding:8px 12px;font-size:13px;margin-bottom:16px}h1{font-size:20px;margin:0 0 12px}"
                    + ".amount{font-size:32px;font-weight:600;margin:12px 0}.row{display:flex;gap:12px;margin-top:20px}"
                    + "button{flex:1;font-size:15px;padding:10px 12px;border-radius:6px;border:1px solid #d0d7de;cursor:pointer}"
                    + ".pay{background:#1f883d;border-color:#1f883d;color:#fff}.cancel{background:#fff;color:#57606a}"
                    + ".muted{color:#57606a;font-size:13px}.error{color:#cf222e}"
                    + ".agree{display:flex;gap:8px;align-items:flex-start;margin-top:16px;font-size:13px;color:#57606a}";

    private HtmlPages() {}

    public static String cashier(CashierService.CashierView view) {
        String tradeNo = escape(view.trade().tradeNo());
        String subject = escape(view.trade().subject());
        String amount = formatFen(view.trade().amountFen());
        String statusNote;
        String body;
        if (view.expired()) {
            statusNote = "<p class=\"error\">交易已过期，无法继续支付，请返回应用重新下单。</p>";
            body = "";
        } else {
            statusNote = "";
            String agreementBox = view.trade().agreementOutUserId() == null
                    ? ""
                    : "<label class=\"agree\"><input type=\"checkbox\" name=\"signAgreement\" value=\"on\" checked/>"
                            + "<span>开通自动续费：到期自动从支付方式扣款，可随时在读者页取消（虚拟签约演示）</span></label>";
            body = "<form method=\"post\" action=\"/vp/cashier/" + tradeNo + "/pay\">"
                    + "<input type=\"hidden\" name=\"nonce\" value=\"" + escape(view.nonce()) + "\"/>"
                    + agreementBox
                    + "<div class=\"row\"><button class=\"pay\" type=\"submit\">确认支付</button>"
                    + "<button class=\"cancel\" type=\"submit\" formaction=\"/vp/cashier/" + tradeNo
                    + "/cancel\" formmethod=\"post\">取消支付</button></div></form>";
        }
        return page(
                "VirtualPay 收银台",
                "<h1>确认支付</h1><div class=\"muted\">商品：" + subject + "</div>"
                        + "<div class=\"amount\">¥" + amount + "</div>"
                        + "<div class=\"muted\">交易号：" + tradeNo + " · 状态："
                        + escape(view.trade().status())
                        + "</div>" + statusNote + body);
    }

    public static String result(String title, String message) {
        return page(
                "VirtualPay",
                "<h1>" + escape(title) + "</h1><p>" + escape(message) + "</p>"
                        + "<p class=\"muted\">支付结果已回传商户。若是从 BookFriend 客户端或网关读者页打开的本页，"
                        + "关闭后回到原页面即可看到订单与余额更新（客户端会自动轮询订单状态）。</p>"
                        + "<p class=\"row\"><button class=\"pay\" type=\"button\" "
                        + "onclick=\"window.close()\">我已看到，关闭本页返回</button></p>");
    }

    private static String page(String title, String content) {
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"/>"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"/>"
                + "<title>" + escape(title) + "</title><style>" + STYLE + "</style></head><body>"
                + "<div class=\"card\"><div class=\"banner\">虚拟支付演示环境 · 仅用于本地演示，不产生真实资金</div>"
                + content + "</div></body></html>";
    }

    public static String formatFen(long fen) {
        return String.format(Locale.ROOT, "%d.%02d", fen / 100, fen % 100);
    }

    public static String escape(String value) {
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

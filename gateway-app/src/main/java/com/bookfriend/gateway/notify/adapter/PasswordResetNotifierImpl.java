package com.bookfriend.gateway.notify.adapter;

import com.bookfriend.gateway.notify.service.OutboundMessageService;
import com.bookfriend.gateway.port.PasswordResetNotifier;
import org.springframework.stereotype.Service;

/** Notify-owned adapter for {@link PasswordResetNotifier}: records a mock email with the code. */
@Service
public class PasswordResetNotifierImpl implements PasswordResetNotifier {

    private static final String TEMPLATE = "PASSWORD_RESET";

    private final OutboundMessageService outboundMessageService;

    public PasswordResetNotifierImpl(OutboundMessageService outboundMessageService) {
        this.outboundMessageService = outboundMessageService;
    }

    @Override
    public void sendResetCode(String email, String code, int ttlMinutes) {
        outboundMessageService.sendEmail(
                email,
                TEMPLATE,
                "BookFriend 找回密码验证码",
                "你的 BookFriend 验证码是 " + code + "，" + ttlMinutes + " 分钟内有效；若非本人操作请忽略。",
                code);
    }
}

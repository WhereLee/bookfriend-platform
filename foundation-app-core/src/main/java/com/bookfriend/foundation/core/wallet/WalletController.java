package com.bookfriend.foundation.core.wallet;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/wallet")
public class WalletController {

    private final WalletService wallet;

    public WalletController(WalletService wallet) {
        this.wallet = wallet;
    }

    @GetMapping
    public WalletView wallet(Authentication authentication) {
        long userId = CurrentUser.id(authentication);
        WalletAccount account = wallet.account(userId);
        return new WalletView(
                account == null ? 0 : account.availableCredits(),
                account == null ? 0 : account.frozenCredits(),
                wallet.lots(userId).stream().map(LotView::from).toList());
    }

    public record WalletView(long availableCredits, long frozenCredits, List<LotView> lots) {
    }

    public record LotView(long id, long sourceOrderId, long grantedCredits, long consumedCredits,
                          String status) {
        static LotView from(CreditLot lot) {
            return new LotView(lot.id(), lot.sourceOrderId(), lot.grantedCredits(),
                    lot.consumedCredits(), lot.status());
        }
    }
}

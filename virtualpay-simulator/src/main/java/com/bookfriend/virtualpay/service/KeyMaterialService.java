package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.crypto.CryptoService;
import com.bookfriend.virtualpay.crypto.PemSupport;
import com.bookfriend.virtualpay.crypto.Rsa2Signer;
import com.bookfriend.virtualpay.repo.AppRepository;
import com.bookfriend.virtualpay.repo.PlatformKeyRepository;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;

/**
 * Seeds the configured merchant app / keys into the channel database (idempotent) and resolves
 * verification (merchant public) and signing (platform private, decrypted from storage) keys.
 */
@Service
public class KeyMaterialService implements ApplicationRunner {

    private final VirtualPayProperties properties;
    private final AppRepository appRepository;
    private final PlatformKeyRepository platformKeyRepository;
    private final CryptoService cryptoService;
    private final Clock clock;
    private final ConcurrentHashMap<String, PrivateKey> privateKeyCache = new ConcurrentHashMap<>();

    public KeyMaterialService(
            VirtualPayProperties properties,
            AppRepository appRepository,
            PlatformKeyRepository platformKeyRepository,
            CryptoService cryptoService,
            Clock clock) {
        this.properties = properties;
        this.appRepository = appRepository;
        this.platformKeyRepository = platformKeyRepository;
        this.cryptoService = cryptoService;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        Instant now = clock.instant();
        VirtualPayProperties.Auth auth = properties.getAuth();
        appRepository.ensureApp(
                auth.getAppId(),
                auth.getMerchantName(),
                PemSupport.toPublicPem(auth.getMerchantPublicKey()),
                auth.getNotifyAllowedHost(),
                now);
        appRepository.ensureMerchantKey(
                auth.getAppId(), auth.getMerchantKid(), PemSupport.toPublicPem(auth.getMerchantPublicKey()), now);
        CryptoService.Encrypted encrypted =
                cryptoService.encrypt(PemSupport.toPrivatePem(auth.getPlatformPrivateKey()));
        platformKeyRepository.ensureKey(
                auth.getPlatformKid(),
                PemSupport.toPublicPem(auth.getPlatformPublicKey()),
                encrypted.kid(),
                encrypted.ciphertext(),
                now);
    }

    public Optional<PublicKey> merchantPublicKey(String appId, String kid) {
        return appRepository.findActiveMerchantKey(appId, kid).map(Rsa2Signer::parsePublicKey);
    }

    public PrivateKey platformPrivateKey() {
        String kid = properties.getAuth().getPlatformKid();
        return privateKeyCache.computeIfAbsent(kid, this::loadPlatformPrivateKey);
    }

    public String platformKid() {
        return properties.getAuth().getPlatformKid();
    }

    private PrivateKey loadPlatformPrivateKey(String kid) {
        PlatformKeyRepository.PlatformKey key = platformKeyRepository
                .findActive(kid)
                .orElseThrow(() -> new IllegalStateException("active platform key missing for kid " + kid));
        String pem = cryptoService.decrypt(key.masterKid(), key.privateKeyCiphertext());
        return Rsa2Signer.parsePrivateKey(pem);
    }
}

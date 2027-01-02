package com.bookfriend.gateway.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.GeneralCodingRules;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Architecture guards for M0. More layered rules (service → mapper boundaries, money-path
 * restrictions) are added together with those packages in M1/M2.
 */
class ArchitectureTest {

    private static JavaClasses productionClasses;

    @BeforeAll
    static void importClasses() {
        productionClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.bookfriend.gateway");
    }

    @Test
    void productionCodeNeverWritesToStandardStreams() {
        GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.check(productionClasses);
    }

    @Test
    void productionCodeUsesSlf4jNotJavaUtilLogging() {
        GeneralCodingRules.NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING.check(productionClasses);
    }

    @Test
    void noFieldInjection() {
        noClasses()
                .should()
                .beAnnotatedWith(Autowired.class)
                .because("constructor injection is mandatory for testability and immutability")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void commonIsAPureLeafPackage() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.common..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.aop..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.jobs..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.mock..",
                        "com.bookfriend.gateway.mq..",
                        "com.bookfriend.gateway.notify..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.payment..",
                        "com.bookfriend.gateway.persistence..",
                        "com.bookfriend.gateway.port..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.reconciliation..",
                        "com.bookfriend.gateway.support..",
                        "com.bookfriend.gateway.wallet..",
                        "com.bookfriend.gateway.web..")
                .because("common is a leaf shared by all features; cross-domain contracts live in ..port..")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void aopOnlyDependsOnCommonAndPorts() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.aop..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.notify..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.payment..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.reconciliation..",
                        "com.bookfriend.gateway.support..",
                        "com.bookfriend.gateway.wallet..")
                .because("audit/idempotency aspects are platform infrastructure; they use ports, not domain internals")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void walletOnlyDependsOnCommonAndPorts() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.wallet..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.aop..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.notify..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.payment..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.reconciliation..",
                        "com.bookfriend.gateway.support..")
                .because("wallet is the money core: it exposes ports and never imports other domains")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void notifyOnlyDependsOnCommonPortsAndItsOwnConfig() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.notify..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.aop..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.payment..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.reconciliation..",
                        "com.bookfriend.gateway.support..",
                        "com.bookfriend.gateway.wallet..")
                .because(
                        "notify is a downstream channel: thresholds arrive through ports, never through other domains' tables")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void reconciliationOnlyDependsOnCommonAopAndPorts() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.reconciliation..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.notify..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.payment..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.support..",
                        "com.bookfriend.gateway.wallet..")
                .because("reconciliation reads domain tables via its own SQL and exposes ports for writers")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void meteringStaysBelowMoneyAndRequestLayers() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.metering..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.notify..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.payment..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.reconciliation..",
                        "com.bookfriend.gateway.support..",
                        "com.bookfriend.gateway.wallet..")
                .because("pricing/metering must stay independent of request orchestration and money mutation")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void supportStaysWithinAllowedDependencies() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.support..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.admin..",
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.billing..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.outbox..",
                        "com.bookfriend.gateway.query..",
                        "com.bookfriend.gateway.reconciliation..",
                        "com.bookfriend.gateway.wallet..")
                .because("support reads other domains only through ..port.. and calls payment services for refunds")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void onlyAuthAndSeedTouchIdentityPersistence() {
        noClasses()
                .that()
                .resideOutsideOfPackages(
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.bootstrap..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("com.bookfriend.gateway.auth.mapper.UserMapper")
                .because(
                        "identity persistence is owned by auth; other domains use port.UserDirectory / port.UserLookup")
                .allowEmptyShould(true)
                .check(productionClasses);
        noClasses()
                .that()
                .resideOutsideOfPackages(
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.bootstrap..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("com.bookfriend.gateway.auth.mapper.RefreshTokenMapper")
                .because("session persistence is owned by auth services")
                .allowEmptyShould(true)
                .check(productionClasses);
        noClasses()
                .that()
                .resideOutsideOfPackages(
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.bootstrap..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("com.bookfriend.gateway.auth.mapper.ServiceTokenMapper")
                .because("service-token persistence is owned by auth services")
                .allowEmptyShould(true)
                .check(productionClasses);
        noClasses()
                .that()
                .resideOutsideOfPackages(
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.config..",
                        "com.bookfriend.gateway.bootstrap..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("com.bookfriend.gateway.auth.model.UserRow")
                .because("user rows stay inside auth; other domains consume port.UserDirectory snapshots")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void adminServicesNeverTouchForeignMappers() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.admin..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.auth.mapper..",
                        "com.bookfriend.gateway.billing.mapper..",
                        "com.bookfriend.gateway.gateway.mapper..",
                        "com.bookfriend.gateway.gateway.upstream.mapper..",
                        "com.bookfriend.gateway.metering.mapper..",
                        "com.bookfriend.gateway.notify.mapper..",
                        "com.bookfriend.gateway.payment.mapper..",
                        "com.bookfriend.gateway.reconciliation.mapper..",
                        "com.bookfriend.gateway.support.mapper..",
                        "com.bookfriend.gateway.wallet.mapper..",
                        "com.bookfriend.gateway.query.mapper..",
                        "com.bookfriend.gateway.outbox.mapper..",
                        "com.bookfriend.gateway.aop.AuditMapper")
                .because(
                        "ops is an application layer: it orchestrates domain services and ports, never foreign mappers")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void noFeatureDependsOnAdminOrQueryReadModel() {
        noClasses()
                .that()
                .resideOutsideOfPackage("com.bookfriend.gateway.admin..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("com.bookfriend.gateway.admin..")
                .because("admin is the top application layer; domains must not depend on it")
                .allowEmptyShould(true)
                .check(productionClasses);
        noClasses()
                .that()
                .resideOutsideOfPackage("com.bookfriend.gateway.query..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("com.bookfriend.gateway.query..")
                .because("query is a top read-model layer; domains expose read ports instead of depending on it")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    /**
     * OPS-NEW-3: admin web controllers return admin-owned DTOs only; they never depend on foreign
     * domain persistence rows / models.
     */
    @Test
    void adminWebControllersNeverDependOnForeignModelRows() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.admin.web..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.aop.model..",
                        "com.bookfriend.gateway.auth.model..",
                        "com.bookfriend.gateway.billing.model..",
                        "com.bookfriend.gateway.gateway.model..",
                        "com.bookfriend.gateway.gateway.upstream.model..",
                        "com.bookfriend.gateway.metering.model..",
                        "com.bookfriend.gateway.notify.model..",
                        "com.bookfriend.gateway.payment.model..",
                        "com.bookfriend.gateway.reconciliation.model..",
                        "com.bookfriend.gateway.support.model..",
                        "com.bookfriend.gateway.wallet.model..")
                .because("admin controllers must expose admin-owned views, not foreign domain rows")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void adminNeverDependsOnForeignDomainModels() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.admin..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.aop.model..",
                        "com.bookfriend.gateway.auth.model..",
                        "com.bookfriend.gateway.billing.model..",
                        "com.bookfriend.gateway.gateway.model..",
                        "com.bookfriend.gateway.gateway.upstream.model..",
                        "com.bookfriend.gateway.metering.model..",
                        "com.bookfriend.gateway.notify.model..",
                        "com.bookfriend.gateway.outbox.model..",
                        "com.bookfriend.gateway.payment.model..",
                        "com.bookfriend.gateway.query.model..",
                        "com.bookfriend.gateway.reconciliation.model..",
                        "com.bookfriend.gateway.support.model..",
                        "com.bookfriend.gateway.wallet.model..")
                .because(
                        "admin is an application layer over domain read ports/services; foreign persistence rows and enums stay inside their domain")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void queryReadModelUsesPortsInsteadOfForeignMappersOrRows() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.query..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.aop.mapper..",
                        "com.bookfriend.gateway.auth.mapper..",
                        "com.bookfriend.gateway.billing.mapper..",
                        "com.bookfriend.gateway.gateway.mapper..",
                        "com.bookfriend.gateway.gateway.upstream.mapper..",
                        "com.bookfriend.gateway.metering.mapper..",
                        "com.bookfriend.gateway.notify.mapper..",
                        "com.bookfriend.gateway.outbox.mapper..",
                        "com.bookfriend.gateway.payment.mapper..",
                        "com.bookfriend.gateway.reconciliation.mapper..",
                        "com.bookfriend.gateway.support.mapper..",
                        "com.bookfriend.gateway.wallet.mapper..",
                        "com.bookfriend.gateway.aop.model..",
                        "com.bookfriend.gateway.auth.model..",
                        "com.bookfriend.gateway.billing.model..",
                        "com.bookfriend.gateway.gateway.model..",
                        "com.bookfriend.gateway.gateway.upstream.model..",
                        "com.bookfriend.gateway.metering.model..",
                        "com.bookfriend.gateway.notify.model..",
                        "com.bookfriend.gateway.outbox.model..",
                        "com.bookfriend.gateway.payment.model..",
                        "com.bookfriend.gateway.reconciliation.model..",
                        "com.bookfriend.gateway.support.model..",
                        "com.bookfriend.gateway.wallet.model..")
                .because(
                        "query is a presentation read layer: it composes domain read ports and must not reach into other domains' mappers or persistence rows")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void billingNeverDependsOnPaymentInternals() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.billing..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("com.bookfriend.gateway.payment..")
                .because("billing reaches the payment channel/orders only through ..port..")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void paymentNeverDependsOnBillingOrWalletInternals() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.payment..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("com.bookfriend.gateway.billing..", "com.bookfriend.gateway.wallet..")
                .because("payment reads the catalog/grants and posts wallet refunds only through ..port..")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    /**
     * I 波收尾: the top-level slices form a DAG. Domains meet only through ..port.., shared read
     * services or the bootstrap composition root, so no domain can depend back on a caller.
     */
    @Test
    void topLevelPackagesAreFreeOfCycles() {
        com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices()
                .matching("com.bookfriend.gateway.(*)..")
                .should()
                .beFreeOfCycles()
                .because("domains must stay acyclic: cross-domain contracts live in ..port.. and wiring in bootstrap")
                .check(productionClasses);
    }

    @Test
    void opsControllersMustDeclarePreAuthorize() {
        com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes()
                .that()
                .resideInAPackage("com.bookfriend.gateway.admin.web..")
                .and()
                .areAnnotatedWith(org.springframework.web.bind.annotation.RestController.class)
                .should()
                .beAnnotatedWith(org.springframework.security.access.prepost.PreAuthorize.class)
                .because(
                        "every ops controller must carry an explicit role guard in addition to the /api/ops/** path rule")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    /**
     * AUTH-7 (tail): ops-facing services must declare an audit log on every transactional write
     * method, so a newly added ops mutation cannot silently ship without an audit trail.
     */
    @Test
    void opsWriteTransactionsDeclareAuditLog() {
        java.util.List<String> violations = new java.util.ArrayList<>();
        for (com.tngtech.archunit.core.domain.JavaClass javaClass : productionClasses) {
            if (!javaClass.getSimpleName().matches("Ops.*Service")) {
                continue;
            }
            for (com.tngtech.archunit.core.domain.JavaMethod method : javaClass.getMethods()) {
                boolean writeTx =
                        method.isAnnotatedWith(org.springframework.transaction.annotation.Transactional.class);
                boolean hasAudit = method.isAnnotatedWith(com.bookfriend.gateway.aop.AuditLog.class);
                if (writeTx && !hasAudit) {
                    violations.add(javaClass.getName() + "#" + method.getName());
                }
            }
        }
        org.assertj.core.api.Assertions.assertThat(violations)
                .as("ops service write transactions must be annotated with @AuditLog")
                .isEmpty();
    }

    /**
     * OPS-30: every audited method of an ops service must be protected by a method/class level
     * {@code @PreAuthorize}, so the high-privilege write lives behind role security even if another
     * bean injects the service directly.
     */
    @Test
    void opsServicesDeclarePreAuthorizeOnAuditedMethods() {
        java.util.List<String> violations = new java.util.ArrayList<>();
        for (com.tngtech.archunit.core.domain.JavaClass javaClass : productionClasses) {
            if (!javaClass.getSimpleName().matches("Ops.*Service")) {
                continue;
            }
            boolean classProtected =
                    javaClass.isAnnotatedWith(org.springframework.security.access.prepost.PreAuthorize.class);
            for (com.tngtech.archunit.core.domain.JavaMethod method : javaClass.getMethods()) {
                boolean audited = method.isAnnotatedWith(com.bookfriend.gateway.aop.AuditLog.class);
                boolean methodProtected =
                        method.isAnnotatedWith(org.springframework.security.access.prepost.PreAuthorize.class);
                if (audited && !classProtected && !methodProtected) {
                    violations.add(javaClass.getName() + "#" + method.getName());
                }
            }
        }
        org.assertj.core.api.Assertions.assertThat(violations)
                .as("audited Ops*Service methods must be protected by @PreAuthorize")
                .isEmpty();
    }

    @Test
    void webControllersNeverTouchPersistenceOrJdbcDirectly() {
        noClasses()
                .that()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.gateway.web..",
                        "com.bookfriend.gateway.auth.web..",
                        "com.bookfriend.gateway.payment.web..",
                        "com.bookfriend.gateway.query.web..",
                        "com.bookfriend.gateway.admin.web..",
                        "com.bookfriend.gateway.web..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.gateway.mapper..",
                        "com.bookfriend.gateway.gateway.upstream.mapper..",
                        "com.bookfriend.gateway.auth.mapper..",
                        "com.bookfriend.gateway.wallet.mapper..",
                        "com.bookfriend.gateway.payment.mapper..",
                        "com.bookfriend.gateway.reconciliation.mapper..",
                        "com.bookfriend.gateway.admin.mapper..",
                        "com.bookfriend.gateway.billing.mapper..",
                        "com.bookfriend.gateway.metering.mapper..",
                        "com.bookfriend.gateway.notify.mapper..",
                        "com.bookfriend.gateway.aop.AuditMapper",
                        "org.springframework.jdbc..",
                        "org.apache.ibatis..")
                .because("controllers call application services only; SQL stays behind mappers")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void businessTimezonesAreCentralizedInBusinessCalendar() {
        noClasses()
                .that()
                .resideOutsideOfPackage("com.bookfriend.gateway.common.time..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.time.ZoneOffset")
                .because("business-day boundaries must flow through BusinessCalendar (Asia/Shanghai)")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void sqlAnnotationsAreForbidden() {
        com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods()
                .should()
                .beAnnotatedWith(org.apache.ibatis.annotations.Select.class)
                .orShould()
                .beAnnotatedWith(org.apache.ibatis.annotations.Insert.class)
                .orShould()
                .beAnnotatedWith(org.apache.ibatis.annotations.Update.class)
                .orShould()
                .beAnnotatedWith(org.apache.ibatis.annotations.Delete.class)
                .because("all SQL must live in XML mapper files with #{} bindings")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void onlyCryptoPackageReadsMasterKeyProperties() {
        noClasses()
                .that()
                .resideOutsideOfPackage("com.bookfriend.gateway.common.crypto..")
                .should()
                .dependOnClassesThat()
                .areAssignableTo(com.bookfriend.gateway.common.crypto.CryptoProperties.class)
                .because("master key material is encapsulated by the keyring")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void upstreamHttpClientIsOnlyUsedByUpstreamPackage() {
        noClasses()
                .that()
                .resideOutsideOfPackages(
                        "com.bookfriend.gateway.gateway.upstream..",
                        "com.bookfriend.gateway.payment.channel..",
                        "com.bookfriend.gateway.support.assistant..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.net.http.HttpClient")
                .because(
                        "only upstream, payment-channel and support-assistant outbound adapters own HTTP client instances")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void meteringNeverDependsOnWalletOrGateway() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.metering..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("com.bookfriend.gateway.wallet..", "com.bookfriend.gateway.gateway..")
                .because("metering is a lower layer: pricing/estimation must stay independent of money mutation")
                .allowEmptyShould(true)
                .check(productionClasses);
    }

    @Test
    void walletNeverDependsOnGatewayOrMetering() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.wallet..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.metering..",
                        "com.bookfriend.gateway.auth..")
                .because("wallet is the money core; it must not depend on request-path or auth layers")
                .allowEmptyShould(true)
                .check(productionClasses);
    }
}

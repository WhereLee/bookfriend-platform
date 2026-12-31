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
    void commonPackageDoesNotDependOnFeaturePackages() {
        noClasses()
                .that()
                .resideInAPackage("com.bookfriend.gateway.common..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.bookfriend.gateway.auth..",
                        "com.bookfriend.gateway.wallet..",
                        "com.bookfriend.gateway.gateway..",
                        "com.bookfriend.gateway.mock..",
                        "com.bookfriend.gateway.config..")
                .because("common is a leaf shared by all features")
                .allowEmptyShould(true)
                .check(productionClasses);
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

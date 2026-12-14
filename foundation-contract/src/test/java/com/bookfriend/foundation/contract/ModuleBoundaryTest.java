package com.bookfriend.foundation.contract;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.bookfriend.foundation")
class ModuleBoundaryTest {

    private static final String[] DOMAINS = {
            "com.bookfriend.foundation.account..",
            "com.bookfriend.foundation.catalog..",
            "com.bookfriend.foundation.wallet..",
            "com.bookfriend.foundation.order..",
            "com.bookfriend.foundation.payment..",
            "com.bookfriend.foundation.flashsale..",
            "com.bookfriend.foundation.quota.."
    };

    @ArchTest
    static final ArchRule common_does_not_depend_on_domains =
            noClasses().that().resideInAPackage("com.bookfriend.foundation.common..")
                    .should().dependOnClassesThat().resideInAnyPackage(DOMAINS)
                    .allowEmptyShould(false);

    @ArchTest
    static final ArchRule account_is_a_leaf =
            noClasses().that().resideInAPackage("com.bookfriend.foundation.account..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.bookfriend.foundation.catalog..",
                            "com.bookfriend.foundation.wallet..",
                            "com.bookfriend.foundation.order..",
                            "com.bookfriend.foundation.payment..",
                            "com.bookfriend.foundation.flashsale..",
                            "com.bookfriend.foundation.quota..")
                    .allowEmptyShould(false);

    @ArchTest
    static final ArchRule wallet_does_not_depend_upwards =
            noClasses().that().resideInAPackage("com.bookfriend.foundation.wallet..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.bookfriend.foundation.catalog..",
                            "com.bookfriend.foundation.order..",
                            "com.bookfriend.foundation.payment..",
                            "com.bookfriend.foundation.flashsale..",
                            "com.bookfriend.foundation.quota..")
                    .allowEmptyShould(false);

    @ArchTest
    static final ArchRule catalog_does_not_depend_upwards =
            noClasses().that().resideInAPackage("com.bookfriend.foundation.catalog..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.bookfriend.foundation.wallet..",
                            "com.bookfriend.foundation.order..",
                            "com.bookfriend.foundation.payment..",
                            "com.bookfriend.foundation.flashsale..",
                            "com.bookfriend.foundation.quota..")
                    .allowEmptyShould(false);
}

package com.offlinepay.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Describes one attack from docs/SECURITY_TEST_PLAN.md, for the results table AttackReport writes. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Attack {
    int number();
    String name();
    String expected();
    /** STRIDE category: Spoofing, Tampering, Repudiation, Information disclosure, Denial of service, Elevation of privilege. */
    String stride();
}

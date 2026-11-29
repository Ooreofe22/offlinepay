package com.offlinepay.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * The bank's clock. Settlement deadlines, revocations and release jobs all read time from
 * here, never from the phone (rule 3). Tests swap in a clock they can move forward.
 */
@Configuration
public class TimeConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}

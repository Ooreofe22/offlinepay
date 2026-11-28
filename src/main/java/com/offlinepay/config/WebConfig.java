package com.offlinepay.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** The admin portal lives in static/portal/. Opening the server's address takes you there. */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("redirect:/portal/");
        registry.addViewController("/portal").setViewName("redirect:/portal/");
        registry.addViewController("/portal/").setViewName("forward:/portal/index.html");
    }
}

package com.modules.mainapp.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;

// @EnableGlobalMethodSecurity non esiste più in Spring Security 7: stesso comportamento (@PreAuthorize/@PostAuthorize
// attivi di default, @Secured abilitato qui).
@Configuration
@EnableMethodSecurity(securedEnabled = true)
public class MethodSecurityConf {

}

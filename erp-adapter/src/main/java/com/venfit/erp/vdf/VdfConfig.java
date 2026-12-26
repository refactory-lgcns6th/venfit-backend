package com.venfit.erp.vdf;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.service.registry.ImportHttpServices;

@Configuration
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
@ImportHttpServices(group = "vdf", types = VdfApi.class)
@ImportHttpServices(group = "vdf-quote", types = VdfQuoteApi.class)
class VdfConfig {

}

package com.venfit.erp.connector.vdf;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.service.registry.ImportHttpServices;

@Configuration
@ConditionalOnExpression(
        "'VDF'.equals('${venfit.erp.connector:}') || 'VDF_MAIL'.equals('${venfit.mail.connector:}')")
@ImportHttpServices(group = "vdf", types = VdfApi.class)
@ImportHttpServices(group = "vdf-quote", types = VdfQuoteApi.class)
class VdfConfig {}

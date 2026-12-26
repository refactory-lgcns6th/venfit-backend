package com.venfit.erp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.util.Assert;

@SpringBootApplication
public class ErpApplication {

    ErpApplication(@Value("${venfit.erp.type}") String type) {
        Assert.state("VDF".equals(type) || "DODAM".equals(type), "지원하지 않는 ERP_TYPE: " + type);
    }

    public static void main(String[] args) {
        SpringApplication.run(ErpApplication.class, args);
    }
}

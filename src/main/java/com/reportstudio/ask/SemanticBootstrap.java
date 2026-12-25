package com.reportstudio.ask;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

@Component
@org.springframework.context.annotation.DependsOn("schemaMigrator")
public class SemanticBootstrap {
    private static final Logger LOG = LoggerFactory.getLogger(SemanticBootstrap.class);
    private final SemanticAdminService admin;

    public SemanticBootstrap(SemanticAdminService admin) {
        this.admin = admin;
    }

    @PostConstruct
    public void start() {
        try {
            admin.importIfEmpty();
            LOG.info("语义层已加载发布版本");
        } catch (Exception ex) {
            LOG.warn("语义层未能从数据库加载，继续使用 classpath catalog.json：{}", ex.getMessage());
        }
    }
}

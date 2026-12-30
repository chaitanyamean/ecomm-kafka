package com.example.ai_service.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Wires up two lightweight DataSources — one for orders, one for inventory.
 * Both use plain JdbcTemplate (no JPA) so there is no ambiguity about which
 * DataSource Spring Boot's auto-configuration should use.
 * JPA auto-configuration is disabled via spring.jpa.* = none in application.yaml.
 */
@Configuration
public class InventoryDataSourceConfig {

    // ── Orders datasource ─────────────────────────────────────────────────────

    @Value("${spring.datasource.url}")
    private String ordersUrl;

    @Value("${spring.datasource.username}")
    private String ordersUsername;

    @Value("${spring.datasource.password}")
    private String ordersPassword;

    @Bean(name = "ordersDataSource")
    public DataSource ordersDataSource() {
        return DataSourceBuilder.create()
                .url(ordersUrl)
                .username(ordersUsername)
                .password(ordersPassword)
                .driverClassName("org.postgresql.Driver")
                .build();
    }

    @Bean(name = "ordersJdbcTemplate")
    public JdbcTemplate ordersJdbcTemplate(
            @Qualifier("ordersDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    // ── Inventory datasource ──────────────────────────────────────────────────

    @Value("${inventory.datasource.url}")
    private String inventoryUrl;

    @Value("${inventory.datasource.username}")
    private String inventoryUsername;

    @Value("${inventory.datasource.password}")
    private String inventoryPassword;

    @Bean(name = "inventoryDataSource")
    public DataSource inventoryDataSource() {
        return DataSourceBuilder.create()
                .url(inventoryUrl)
                .username(inventoryUsername)
                .password(inventoryPassword)
                .driverClassName("org.postgresql.Driver")
                .build();
    }

    @Bean(name = "inventoryJdbcTemplate")
    public JdbcTemplate inventoryJdbcTemplate(
            @Qualifier("inventoryDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}

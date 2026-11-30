package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.service.backup.DatabaseBackupService;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.broker.QuoteSource;
import com.trading.scanner.swing.portfolio.OrderEngine;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Starts a Spring context with every swing component and mocks of what the rest of the application provides: proves the beans can be built and wired, which only a start would show. */
class SwingWiringDbTest extends SwingDbTestBase {

    @Configuration
    @EnableConfigurationProperties(SwingProperties.class)
    @ComponentScan({"com.trading.scanner.swing.broker", "com.trading.scanner.swing.ops", "com.trading.scanner.swing.portfolio", "com.trading.scanner.swing.data", "com.trading.scanner.swing.strategy"})
    static class Config {
        @Bean TradingCalendar calendar() { return mock(TradingCalendar.class); }
        @Bean TimeProvider time() { return mock(TimeProvider.class); }
        @Bean RuntimeAlertService alerts() { return mock(RuntimeAlertService.class); }
        @Bean DatabaseBackupService backups() { return mock(DatabaseBackupService.class); }
        @Bean javax.sql.DataSource dataSource() { return mock(javax.sql.DataSource.class); }
        @Bean RuntimeAutomationProperties automation() { return new RuntimeAutomationProperties(); }
    }

    @Test
    void everySwingComponentIsCreatedAndWiredWithTheSwitchOn() {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("t", java.util.Map.of("swing.enabled", "true")));
            ctx.registerBean(JdbcTemplate.class, () -> jdbc);
            ctx.registerBean(TransactionTemplate.class, () -> tx);
            ctx.register(Config.class);
            ctx.refresh();
            assertNotNull(ctx.getBean(SwingExecution.class));
            assertNotNull(ctx.getBean(SwingScheduler.class));
            assertNotNull(ctx.getBean(SwingReportMailer.class));
            assertNotNull(ctx.getBean(SwingController.class));
            assertNotNull(ctx.getBean(SwingPageController.class));
            assertNotNull(ctx.getBean(OrderEngine.class));
            assertNotNull(ctx.getBean(QuoteSource.class), "the Angel One quote source");
        }
    }

    @Test
    void withTheSwitchOffNothingOfSwingIsCreated() {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("t", java.util.Map.of("swing.enabled", "false")));
            ctx.registerBean(JdbcTemplate.class, () -> jdbc);
            ctx.registerBean(TransactionTemplate.class, () -> tx);
            ctx.register(Config.class);
            ctx.refresh();
            assertEquals(0, ctx.getBeansOfType(SwingExecution.class).size());
            assertEquals(0, ctx.getBeansOfType(OrderEngine.class).size());
        }
    }
}

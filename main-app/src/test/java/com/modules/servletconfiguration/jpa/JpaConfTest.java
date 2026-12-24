package com.modules.servletconfiguration.jpa;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.AnnotationConfigRegistry;
import org.springframework.core.env.MapPropertySource;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.*;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Connessioni a PostgreSQL riusate e interrogazioni non scritte nel log. Driver finto: nessun database. */
class JpaConfTest {

    private static final AtomicInteger OPENED = new AtomicInteger();

    /** Driver "jdbc:finto:" che conta le connessioni aperte davvero. */
    public static class CountingDriver implements Driver {
        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            OPENED.incrementAndGet();
            Connection c = mock(Connection.class);
            when(c.isValid(anyInt())).thenReturn(true);
            when(c.getAutoCommit()).thenReturn(true);
            return c;
        }

        @Override public boolean acceptsURL(String url) { return url.startsWith("jdbc:finto:"); }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 1; }
        @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; }
        @Override public Logger getParentLogger() { return Logger.getGlobal(); }
    }

    private final CountingDriver driver = new CountingDriver();

    @BeforeEach
    void setUp() throws SQLException {
        OPENED.set(0);
        DriverManager.registerDriver(driver);
    }

    @AfterEach
    void tearDown() throws SQLException {
        DriverManager.deregisterDriver(driver);
    }

    /** Legge le proprietà come farebbe Spring, senza creare i bean (l'EntityManagerFactory vorrebbe un database). */
    private static JpaConf conf(Map<String, Object> extra) {
        Map<String, Object> props = new HashMap<>(Map.of(
                "spring.datasource.url", "jdbc:finto:x ", // spazio in fondo: nei file .properties non viene tolto
                "spring.datasource.username", "u",
                "spring.datasource.password", "p",
                "spring.datasource.driver-class-name", CountingDriver.class.getName()));
        props.putAll(extra);
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
            ((AnnotationConfigRegistry) ctx).register(org.springframework.context.support.PropertySourcesPlaceholderConfigurer.class);
            ctx.refresh();
            JpaConf conf = new JpaConf();
            ctx.getAutowireCapableBeanFactory().autowireBean(conf);
            return conf;
        }
    }

    @Test
    void connectionsAreReused() throws SQLException {
        DataSource ds = conf(Map.of("app.datasource.max-pool-size", 1)).dataSource();
        try {
            for (int i = 0; i < 20; i++) {
                try (Connection c = ds.getConnection()) {
                    assertNotNull(c);
                }
            }
            assertEquals(1, OPENED.get());
        } finally {
            if (ds instanceof HikariDataSource h) h.close();
        }
    }

    @Test
    void poolSizeHasADefaultAndCanBeSet() {
        try (HikariDataSource ds = (HikariDataSource) conf(Map.of()).dataSource()) {
            assertEquals(20, ds.getMaximumPoolSize());
            assertEquals(5, ds.getMinimumIdle());
        }
        try (HikariDataSource ds = (HikariDataSource) conf(Map.of("app.datasource.max-pool-size", 3)).dataSource()) {
            assertEquals(3, ds.getMaximumPoolSize());
            assertEquals(3, ds.getMinimumIdle());
        }
        assertEquals(0, OPENED.get(), "nessuna connessione finché non serve");
    }

    @Test
    void queriesAreNotLoggedUnlessAsked() {
        assertEquals(false, showSql(conf(Map.of())));
        assertEquals(true, showSql(conf(Map.of("app.jpa.show-sql", true))));
    }

    private static Object showSql(JpaConf conf) {
        return ReflectionTestUtils.invokeMethod((HibernateJpaVendorAdapter) conf.hibernateJpaVendorAdapter(), "isShowSql");
    }
}

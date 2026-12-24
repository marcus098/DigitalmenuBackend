package com.modules.webfluxmodule.configurations;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionFactoryProvider;
import io.r2dbc.postgresql.client.SSLMode;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class DatabaseConfig {

    @Value("${postgresql.driver}")
    private String driver;

    @Value("${postgresql.host}")
    private String host;

    @Value("${postgresql.password}")
    private String password;

    @Value("${postgresql.database}")
    private String database;

    @Value("${postgresql.port}")
    private int port;

    @Value("${postgresql.user}")
    private String user;

    @Value("${postgresql.ssl}")
    private boolean ssl;

    /**
     * Connessioni a PostgreSQL aperte al massimo, riusate da una richiesta all'altra: finite quelle, le altre
     * interrogazioni aspettano (al massimo 30 secondi). Si sommano a quelle di main-app (app.datasource.max-pool-size):
     * il totale deve restare sotto il max_connections del database (100 di base).
     */
    @Value("${app.r2dbc.max-pool-size:20}")
    private int maxPoolSize;

    @Bean(destroyMethod = "dispose")
    public ConnectionPool connectionFactory() {
        return pool(ConnectionFactories.get(ConnectionFactoryOptions.builder()
                .option(ConnectionFactoryOptions.DRIVER, driver)
                .option(ConnectionFactoryOptions.HOST, host)
                .option(ConnectionFactoryOptions.PORT, port)
                .option(ConnectionFactoryOptions.DATABASE, database)
                .option(ConnectionFactoryOptions.USER, user) // Sostituisci con il tuo utente
                .option(ConnectionFactoryOptions.PASSWORD, password) // Sostituisci con la tua password
                .option(ConnectionFactoryOptions.SSL, ssl) // Disabilita SSL
                .option(PostgresqlConnectionFactoryProvider.SSL_MODE, SSLMode.DISABLE) // Disabilita SSL
                .build()), maxPoolSize);
    }

    static ConnectionPool pool(ConnectionFactory driver, int maxSize) {
        return new ConnectionPool(ConnectionPoolConfiguration.builder(driver)
                .name("dineup-webflux")
                .initialSize(1)
                .maxSize(maxSize)
                .maxIdleTime(Duration.ofMinutes(10))
                .maxLifeTime(Duration.ofMinutes(30))
                .maxAcquireTime(Duration.ofSeconds(30))
                .build());
    }
}

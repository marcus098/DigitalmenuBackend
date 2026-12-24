package com.modules.servletconfiguration.jpa;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.jpa.HibernatePersistenceProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.JpaVendorAdapter;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;


@Configuration
@EntityScan(basePackages = {
        "com.modules.ingredientmodule.model",
        "com.modules.productmodule.model",
        "com.modules.stylemodule.models",
        "com.modules.cardmodule.models",
        "com.modules.waitermodule.model",
        "com.modules.authmodule.model",
        "com.modules.categorymodule.model",
        "com.modules.tablemodule.model",
        "com.modules.ordermodule.model",
        "com.modules.filemodule.model",
        "com.modules.mainapp.esl",
        "com.modules.mainapp.payment.entity",
        "com.modules.takeawaymodule.model",
        "com.modules.deliverymodule.model",
        "com.modules.mainapp.reservation.entity",
        "com.modules.pushmodule.model",
        "com.modules.translationmodule.model",
        "com.modules.aimodule.model"
})
public class JpaConf {
    @Value("${spring.datasource.url}")
    private String url;

    @Value("${spring.datasource.username}")
    private String username;

    @Value("${spring.datasource.password}")
    private String password;

    @Value("${spring.datasource.driver-class-name}")
    private String driverClassName;

    /**
     * Connessioni a PostgreSQL aperte al massimo. Una richiesta web ne tiene una solo mentre legge o scrive (o per
     * tutta una @Transactional): finite quelle, le altre aspettano (al massimo 30 secondi). La somma di tutti i programmi che usano il database deve
     * restare sotto il suo max_connections (100 di base).
     */
    @Value("${app.datasource.max-pool-size:20}")
    private int maxPoolSize;

    /** Scrive ogni interrogazione nel log: solo per cercare un problema, mai in produzione. */
    @Value("${app.jpa.show-sql:false}")
    private boolean showSql;

    @Bean
    public LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
        LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(dataSource);
        factory.setPackagesToScan(
                "com.modules.ingredientmodule.model",
                "com.modules.productmodule.model",
                "com.modules.stylemodule.models",
                "com.modules.cardmodule.models",
                "com.modules.waitermodule.model",
                "com.modules.authmodule.model",
                "com.modules.categorymodule.model",
                "com.modules.tablemodule.model",
                "com.modules.ordermodule.model",
                "com.modules.filemodule.model",
                "com.modules.mainapp.esl",
                "com.modules.mainapp.payment.entity",
        "com.modules.takeawaymodule.model",
        "com.modules.deliverymodule.model",
                "com.modules.mainapp.reservation.entity",
                "com.modules.pushmodule.model",
                "com.modules.translationmodule.model",
                "com.modules.aimodule.model"
        );
        factory.setJpaVendorAdapter(hibernateJpaVendorAdapter());
        factory.setPersistenceProviderClass(HibernatePersistenceProvider.class);
        return factory;
    }

    @Bean
    public PlatformTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
        return new JpaTransactionManager(entityManagerFactory);
    }

    @Bean
    public JpaVendorAdapter hibernateJpaVendorAdapter() {
        HibernateJpaVendorAdapter adapter = new HibernateJpaVendorAdapter();
        adapter.setGenerateDdl(true);
        adapter.setShowSql(showSql);
        return adapter;
    }

    @Bean
    public DataSource dataSource() {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("dineup-main");
        dataSource.setJdbcUrl(url.trim());
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        dataSource.setDriverClassName(driverClassName.trim());
        dataSource.setMaximumPoolSize(maxPoolSize);
        dataSource.setMinimumIdle(Math.min(5, maxPoolSize));
        return dataSource;
    }

}
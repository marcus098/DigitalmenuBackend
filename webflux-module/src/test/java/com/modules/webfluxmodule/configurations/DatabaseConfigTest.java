package com.modules.webfluxmodule.configurations;

import com.modules.webfluxmodule.models.db.AgencyR2dbc;
import com.modules.webfluxmodule.repositories.WebfluxAgencyRepository;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.r2dbc.repository.support.R2dbcRepositoryFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Connessioni a PostgreSQL riusate e con un limite. Driver finto: nessun database. */
class DatabaseConfigTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private final AtomicInteger opened = new AtomicInteger();
    private ConnectionPool pool;

    @AfterEach
    void tearDown() {
        if (pool != null) pool.dispose();
    }

    private DatabaseClient client(int maxSize) {
        pool = DatabaseConfig.pool(new FakeDriver(), maxSize);
        return DatabaseClient.create(pool);
    }

    private static Mono<Integer> query(DatabaseClient client) {
        return client.sql("SELECT 1").map((row, meta) -> 1).one();
    }

    @Test
    void leConnessioniSiRiusano() {
        DatabaseClient client = client(20);
        for (int i = 0; i < 50; i++) assertEquals(1, query(client).block(WAIT));
        assertEquals(1, opened.get());
    }

    @Test
    void moltiInsieme_maiOltreIlLimite_eTuttiFiniscono() {
        DatabaseClient client = client(4);
        assertEquals(200, Flux.range(0, 200).flatMap(i -> query(client), 200).count().block(Duration.ofSeconds(20)));
        assertEquals(4, opened.get());
    }

    /**
     * Gli aggiornamenti in tempo reale restano aperti per ore dopo una sola lettura (AllController.streamAuthUpdates e
     * streamPublicUpdates): se tenessero la connessione, bastano pochi schermi accesi per finire il limite.
     */
    @Test
    void unFlussoApertoPerOreNonTieneLaConnessione() {
        DatabaseClient client = client(1);
        Disposable stream = query(client).flatMapMany(x -> Flux.never()).subscribe();
        assertEquals(1, query(client).block(WAIT));

        WebfluxAgencyRepository agencies = new R2dbcRepositoryFactory(new R2dbcEntityTemplate(pool))
                .getRepository(WebfluxAgencyRepository.class);
        AtomicInteger found = new AtomicInteger();
        Disposable updates = agencies.findByIdAndDeleted(7L, false).flatMapMany((AgencyR2dbc a) -> {
            found.incrementAndGet();
            return Flux.never();
        }).subscribe();
        assertEquals(1, query(client).block(WAIT));
        assertEquals(1, found.get());
        stream.dispose();
        updates.dispose();
    }

    /** Ogni interrogazione restituisce una riga vuota dopo qualche millisecondo. */
    private class FakeDriver implements ConnectionFactory {
        @Override
        public Mono<Connection> create() {
            return Mono.fromSupplier(() -> {
                opened.incrementAndGet();
                Connection c = mock(Connection.class);
                when(c.validate(any())).thenReturn(Mono.just(true));
                when(c.close()).thenReturn(Mono.empty());
                when(c.isAutoCommit()).thenReturn(true);
                Statement s = mock(Statement.class);
                when(c.createStatement(anyString())).thenReturn(s);
                when(s.returnGeneratedValues(any(String[].class))).thenReturn(s);
                when(s.execute()).thenAnswer(i -> Mono.delay(Duration.ofMillis(5)).map(x -> result()));
                return c;
            });
        }

        @SuppressWarnings("unchecked")
        private Result result() {
            Result r = mock(Result.class);
            RowMetadata meta = mock(RowMetadata.class);
            when(meta.getColumnMetadatas()).thenAnswer(i -> List.of());
            Row row = mock(Row.class);
            when(row.getMetadata()).thenReturn(meta);
            when(r.map(any(BiFunction.class))).thenAnswer(i ->
                    Flux.just(((BiFunction<Row, RowMetadata, ?>) i.getArgument(0)).apply(row, meta)));
            return r;
        }

        @Override
        public ConnectionFactoryMetadata getMetadata() {
            return () -> "PostgreSQL";
        }
    }
}

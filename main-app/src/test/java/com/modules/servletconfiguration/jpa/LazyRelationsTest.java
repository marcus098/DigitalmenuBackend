package com.modules.servletconfiguration.jpa;

import com.modules.authmodule.model.SsoSession;
import com.modules.authmodule.repository.SsoSessionRepository;
import jakarta.persistence.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.data.jpa.repository.Query;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * spring.jpa.open-in-view è spento: una relazione "pigra" letta dopo la fine della transazione darebbe errore
 * (LazyInitializationException). Oggi ce n'è una sola, e chi la usa la carica nella stessa interrogazione.
 * Se questa prova fallisce per una relazione nuova: caricarla con una join fetch, poi aggiungerla qui.
 */
class LazyRelationsTest {

    @Test
    void laSolaRelazionePigraELUtenteDellaSessioneSso() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(Entity.class));
        List<String> lazy = new ArrayList<>();
        int entities = 0;
        for (String pkg : JpaConf.class.getAnnotation(EntityScan.class).basePackages()) {
            for (var bean : scan.findCandidateComponents(pkg)) {
                entities++;
                for (Class<?> c = Class.forName(bean.getBeanClassName()); c != Object.class; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (isLazy(f)) lazy.add(c.getSimpleName() + "." + f.getName());
                    }
                }
            }
        }
        assertTrue(entities >= 25, "entità trovate: " + entities);
        assertEquals(List.of(SsoSession.class.getSimpleName() + ".user"), lazy);

        assertTrue(SsoSessionRepository.class.getMethod("findWithUser", Long.class).getAnnotation(Query.class).value()
                .contains("join fetch s.user"));
    }

    private static boolean isLazy(Field f) {
        if (f.isAnnotationPresent(OneToMany.class)) return f.getAnnotation(OneToMany.class).fetch() == FetchType.LAZY;
        if (f.isAnnotationPresent(ManyToMany.class)) return f.getAnnotation(ManyToMany.class).fetch() == FetchType.LAZY;
        if (f.isAnnotationPresent(ElementCollection.class)) return f.getAnnotation(ElementCollection.class).fetch() == FetchType.LAZY;
        if (f.isAnnotationPresent(ManyToOne.class)) return f.getAnnotation(ManyToOne.class).fetch() == FetchType.LAZY;
        if (f.isAnnotationPresent(OneToOne.class)) return f.getAnnotation(OneToOne.class).fetch() == FetchType.LAZY;
        return f.isAnnotationPresent(Basic.class) && f.getAnnotation(Basic.class).fetch() == FetchType.LAZY;
    }
}

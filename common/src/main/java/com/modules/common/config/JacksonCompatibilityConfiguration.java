package com.modules.common.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedConstructor;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;

/**
 * Mapper JSON di Spring (risposte e corpi delle richieste HTTP, consumer Kafka di webflux) con le stesse regole sui
 * costruttori di Spring Boot 3 (Jackson 2 + ParameterNamesModule).
 * <p>
 * Con i nomi dei parametri attivi ({@code spring.jackson.mapper.detect-parameter-names=true}, necessario per le
 * classi con un solo costruttore con argomenti, es. {@code UpdateTables}, e per l'ordine delle proprietà di
 * {@code AuthResponse}) Jackson 3 userebbe un costruttore con argomenti non annotato anche quando la classe ha il
 * costruttore vuoto: cambierebbero il modo in cui vengono letti molti DTO (es. {@code LoginUser}, {@code CategoryDto})
 * e l'ordine delle proprietà in uscita (es. {@code ComandHistoryEntry}). Jackson 2 in quel caso usava sempre il
 * costruttore vuoto + setter: qui si ripristina quella regola. Le classi senza costruttore vuoto, i record e i
 * costruttori con {@code @JsonCreator} non cambiano.
 */
@Configuration(proxyBeanMethods = false)
public class JacksonCompatibilityConfiguration {

    @Bean
    public JsonMapperBuilderCustomizer jackson2ConstructorRules() {
        return builder -> builder.annotationIntrospector(new Jackson2ConstructorRulesIntrospector());
    }

    /** {@link JacksonAnnotationIntrospector} con la regola di Jackson 2 sui costruttori impliciti. */
    public static class Jackson2ConstructorRulesIntrospector extends JacksonAnnotationIntrospector {

        @Override
        public JsonCreator.Mode findCreatorAnnotation(MapperConfig<?> config, Annotated a) {
            JsonCreator.Mode mode = super.findCreatorAnnotation(config, a);
            if (mode == null && a instanceof AnnotatedConstructor ctor && ctor.getParameterCount() > 0
                    && !ctor.getDeclaringClass().isRecord() && hasNoArgConstructor(ctor.getDeclaringClass())) {
                return JsonCreator.Mode.DISABLED;
            }
            return mode;
        }

        private static boolean hasNoArgConstructor(Class<?> type) {
            try {
                type.getDeclaredConstructor();
                return true;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    }
}

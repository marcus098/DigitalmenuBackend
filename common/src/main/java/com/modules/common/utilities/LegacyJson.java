package com.modules.common.utilities;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Jackson 3 con il comportamento di Jackson 2 per gli ObjectMapper "privati" del progetto
 * (quelli creati con {@code new ObjectMapper()} prima del passaggio a Spring Boot 4).
 * <p>
 * Il mapper di Spring (risposte HTTP) è configurato a parte con {@code spring.jackson.use-jackson2-defaults=true}.
 * Qui servono:
 * <ul>
 *   <li>{@link #newMapper()}: stessi default di {@code new ObjectMapper()} di Jackson 2 (proprietà non ordinate
 *   alfabeticamente, null sui primitivi accettato, campi sconosciuti rifiutati, date come timestamp...);</li>
 *   <li>{@link #text(JsonNode)} / {@link #textValue(JsonNode)}: in Jackson 3 {@code asText()} su un nodo null
 *   restituisce "" (in Jackson 2 "null") e su un oggetto/array lancia un'eccezione (in Jackson 2 ""), mentre
 *   {@code textValue()} su un nodo non testuale lancia un'eccezione (in Jackson 2 null).</li>
 * </ul>
 * Per i numeri si usano le varianti con default ({@code asInt(0)}, {@code asDouble(0.0)}, {@code asBoolean(false)},
 * {@code asLong(0L)}), che in Jackson 3 hanno la stessa semantica degli {@code asXxx()} di Jackson 2: senza default,
 * in Jackson 3 una stringa non numerica lancia un'eccezione invece di dare 0.
 */
public final class LegacyJson {

    private LegacyJson() {
    }

    /** Equivalente di {@code new ObjectMapper()} di Jackson 2. */
    public static JsonMapper newMapper() {
        return JsonMapper.builderWithJackson2Defaults().build();
    }

    /** {@code JsonNode.asText()} di Jackson 2: "null" per un nodo null, "" per oggetti e array. */
    public static String text(JsonNode node) {
        if (node.isNull()) return "null";
        if (node.isContainer()) return "";
        return node.asString();
    }

    /** {@code JsonNode.textValue()} di Jackson 2: il testo solo se il nodo è una stringa, altrimenti null. */
    public static String textValue(JsonNode node) {
        return node.isString() ? node.stringValue() : null;
    }
}

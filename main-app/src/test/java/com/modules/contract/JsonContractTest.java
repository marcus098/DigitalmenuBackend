package com.modules.contract;

import com.modules.authmodule.request.LoginUser;
import com.modules.common.config.JacksonCompatibilityConfiguration;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.ComandTakenBy;
import com.modules.common.model.enums.ComandStatus;
import com.modules.common.responses.AuthResponse;
import com.modules.common.responses.DataResponse;
import com.modules.printmodule.dto.PrintJobDto;
import com.modules.takeawaymodule.dto.PauseStatusDto;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contratto JSON con web, app Expo e webflux: le stringhe attese sono state prodotte dal mapper di Spring Boot 3.4
 * (Jackson 2) PRIMA della migrazione, con lo stesso codice di questo test. Il mapper qui è quello autoconfigurato da
 * Boot 4 (Jackson 3) con i default impostati da LegacyPropertiesEnvironmentPostProcessor
 * ({@code spring.jackson.use-jackson2-defaults=true}): se una di queste stringhe cambia, cambia l'API.
 * <p>
 * Nota: {@link AuthResponse} è sempre uscito con {@code "new"} (getter {@code isNew()}), non {@code "isNew"}.
 */
@SpringBootTest(classes = {JacksonAutoConfiguration.class, JacksonCompatibilityConfiguration.class})
class JsonContractTest {

    @Autowired
    JsonMapper mapper;

    public static class Mixed {
        public Date date = new Date(1765102530123L);
        public OffsetDateTime odt = OffsetDateTime.of(2026, 12, 7, 10, 15, 30, 0, ZoneOffset.ofHours(1));
        public LocalDate ld = LocalDate.of(2026, 12, 7);
        public LocalTime lt = LocalTime.of(19, 30);
        public LocalDateTime ldt = LocalDateTime.of(2026, 12, 7, 10, 15, 30);
        public Instant instant = Instant.ofEpochMilli(1765102530000L);
        public BigDecimal price = new BigDecimal("12.50");
        public double d = 3.0;
        public float f = 1.5f;
        public Long nullLong = null;
        public Optional<String> opt = Optional.of("x");
        public Map<String, Object> map = new LinkedHashMap<>(Map.of("k", 1));
        public Duration dur = Duration.ofMinutes(90);
        public char[] chars = {'a'};
        public byte[] bytes = {1, 2};
    }

    public static class Prims {
        public int n = 5;
        public boolean b = true;
        public long l = 9;
    }

    /** DTO di richiesta senza costruttore vuoto: serve il rilevamento dei nomi dei parametri. */
    public static class CtorOnly {
        private final String name;
        private final int qty;

        public CtorOnly(String name, int qty) {
            this.name = name;
            this.qty = qty;
        }

        public String getName() { return name; }
        public int getQty() { return qty; }
    }

    /** Costruttore vuoto + costruttore con argomenti (come LoginUser, CategoryDto...): Jackson 2 usava il vuoto + setter. */
    public static class Both {
        private int a;
        private String b;
        public Both() {}
        public Both(String b, int a) { this.b = b + "!"; this.a = a * 2; }
        public int getA() { return a; }
        public void setA(int a) { this.a = a; }
        public String getB() { return b; }
        public void setB(String b) { this.b = b; }
    }

    /** Un solo costruttore con argomenti in ordine diverso dai campi (come UpdateTables, AuthResponse). */
    public static class Rev {
        private final int a;
        private final String b;
        public Rev(String b, int a) { this.b = b; this.a = a; }
        public int getA() { return a; }
        public String getB() { return b; }
    }

    public record Rec(String z, int a) {}

    public static class Times {
        public LocalDateTime ldt;
        public OffsetDateTime odt;
        public Date date;
        public LocalTime lt;
    }

    private String json(Object o) {
        return mapper.writeValueAsString(o);
    }

    /** "OK " + JSON riserializzato, oppure "FAIL" se la lettura viene rifiutata. */
    private String read(String json, Class<?> type) {
        try {
            return "OK " + mapper.writeValueAsString(mapper.readValue(json, type));
        } catch (Exception e) {
            return "FAIL";
        }
    }

    private static AuthResponse loginOk() {
        return new AuthResponse(200, "pizzeria_da_mario", "Mario", "Rossi", "owner@pizzeria.it", "tok", 7, true, 1L, 30);
    }

    @Test
    void authResponses() {
        assertEquals("{\"status\":200,\"localname\":\"pizzeria_da_mario\",\"name\":\"Mario\",\"surname\":\"Rossi\",\"email\":\"owner@pizzeria.it\",\"accessToken\":\"tok\",\"idAgency\":7,\"time\":1,\"controlsVariable\":30,\"new\":true}",
                json(loginOk()));

        AuthResponse imp = new AuthResponse(200, "pizzeria_da_mario", "Mario", "Rossi", "owner@pizzeria.it", "tok", 7, true, 0L, 30);
        imp.setImpersonatedBy("boss@platform.it");
        assertEquals("{\"status\":200,\"localname\":\"pizzeria_da_mario\",\"name\":\"Mario\",\"surname\":\"Rossi\",\"email\":\"owner@pizzeria.it\",\"accessToken\":\"tok\",\"idAgency\":7,\"time\":0,\"controlsVariable\":30,\"impersonatedBy\":\"boss@platform.it\",\"new\":true}",
                json(imp));

        assertEquals("{\"status\":401,\"localname\":\"-1\",\"name\":\"-1\",\"surname\":\"-1\",\"email\":\"-1\",\"accessToken\":\"-1\",\"idAgency\":-1,\"time\":null,\"controlsVariable\":1,\"new\":false}",
                json(new AuthResponse(401, "-1", "-1", "-1", "-1", "-1", -1, false, null, 1)));
    }

    @Test
    void dataResponses() {
        assertEquals("{\"newAuthToken\":\"tok\",\"data\":{\"status\":200,\"localname\":\"pizzeria_da_mario\",\"name\":\"Mario\",\"surname\":\"Rossi\",\"email\":\"owner@pizzeria.it\",\"accessToken\":\"tok\",\"idAgency\":7,\"time\":1,\"controlsVariable\":30,\"new\":true}}",
                json(new DataResponse<>("tok", loginOk())));
        assertEquals("{\"newAuthToken\":null,\"data\":true}", json(new DataResponse<>(true)));
        assertEquals("[]", json(List.of()));
    }

    @Test
    void datesAndNumbers() {
        ComandHistoryEntry h = ComandHistoryEntry.status(new ComandTakenBy(3L, "Luca"), ComandStatus.values()[0], ComandStatus.values()[1]);
        h.setAt(LocalDateTime.of(2026, 12, 7, 10, 15, 30, 123_000_000));
        assertEquals("{\"at\":\"2026-12-07T10:15:30.123\",\"by\":{\"id\":3,\"name\":\"Luca\"},\"action\":\"STATUS\",\"from\":\"AWAIT\",\"to\":\"PENDING\",\"changes\":[]}",
                json(h));
        assertEquals("{\"id\":\"j1\",\"comandId\":\"c1\",\"kind\":null,\"status\":null,\"attempts\":2,\"createdAt\":\"2025-12-07T10:15:30.123Z\",\"sentAt\":null,\"printedAt\":null,\"lastError\":null,\"preview\":\"p\"}",
                json(new PrintJobDto("j1", "c1", null, null, 2, Instant.ofEpochMilli(1765102530123L), null, null, null, "p")));
        assertEquals("{\"paused\":true,\"pausedUntil\":\"2026-12-07T22:00:00\"}",
                json(new PauseStatusDto(true, LocalDateTime.of(2026, 12, 7, 22, 0))));
        assertEquals("{\"date\":\"2025-12-07T10:15:30.123+00:00\",\"odt\":\"2026-12-07T10:15:30+01:00\",\"ld\":\"2026-12-07\",\"lt\":\"19:30:00\",\"ldt\":\"2026-12-07T10:15:30\",\"instant\":\"2025-12-07T10:15:30Z\",\"price\":12.50,\"d\":3.0,\"f\":1.5,\"nullLong\":null,\"opt\":\"x\",\"map\":{\"k\":1},\"dur\":\"PT1H30M\",\"chars\":\"a\",\"bytes\":\"AQI=\"}",
                json(new Mixed()));
        assertEquals("{\"name\":\"pane\",\"qty\":2}", json(new CtorOnly("pane", 2)));
    }

    @Test
    void requestsAcceptedAsBefore() {
        assertEquals("OK {\"emailUsername\":\"a\",\"password\":\"b\",\"recaptchaToken\":null}",
                read("{\"emailUsername\":\"a\",\"password\":\"b\",\"foo\":1}", LoginUser.class));
        assertEquals("OK {\"n\":0,\"b\":false,\"l\":0}", read("{\"n\":null,\"b\":null,\"l\":null}", Prims.class));
        assertEquals("OK {\"n\":7,\"b\":true,\"l\":8}", read("{\"n\":\"7\",\"b\":\"true\",\"l\":\"8\"}", Prims.class));
        assertEquals("OK {\"n\":7,\"b\":true,\"l\":9}", read("{\"n\":7.9}", Prims.class));
        assertEquals("OK {\"name\":\"pane\",\"qty\":3}", read("{\"name\":\"pane\",\"qty\":3}", CtorOnly.class));
        assertEquals("OK {\"ldt\":\"2026-12-07T10:15:30\",\"odt\":null,\"date\":null,\"lt\":null}", read("{\"ldt\":\"2026-12-07T10:15:30\"}", Times.class));
        assertEquals("OK {\"ldt\":\"2026-12-07T10:15:30.123\",\"odt\":null,\"date\":null,\"lt\":null}", read("{\"ldt\":\"2026-12-07T10:15:30.123Z\"}", Times.class));
        assertEquals("OK {\"ldt\":\"2026-12-07T10:15:30\",\"odt\":null,\"date\":null,\"lt\":null}", read("{\"ldt\":[2026,12,7,10,15,30]}", Times.class));
        assertEquals("OK {\"ldt\":null,\"odt\":\"2026-12-07T10:15:30.123Z\",\"date\":null,\"lt\":null}", read("{\"odt\":\"2026-12-07T10:15:30.123Z\"}", Times.class));
        assertEquals("OK {\"ldt\":null,\"odt\":null,\"date\":\"2026-12-07T10:15:30.123+00:00\",\"lt\":null}", read("{\"date\":\"2026-12-07T10:15:30.123Z\"}", Times.class));
        assertEquals("OK {\"ldt\":null,\"odt\":null,\"date\":\"2025-12-07T10:15:30.123+00:00\",\"lt\":null}", read("{\"date\":1765102530123}", Times.class));
        assertEquals("OK {\"ldt\":null,\"odt\":null,\"date\":\"2026-12-07T00:00:00.000+00:00\",\"lt\":null}", read("{\"date\":\"2026-12-07\"}", Times.class));
        assertEquals("OK {\"ldt\":null,\"odt\":null,\"date\":null,\"lt\":\"19:30:00\"}", read("{\"lt\":\"19:30\"}", Times.class));
        assertEquals("OK {\"ldt\":null,\"odt\":null,\"date\":null,\"lt\":null}", read("{\"ldt\":\"\"}", Times.class));
        assertEquals("OK {\"n\":1,\"b\":true,\"l\":9}", read("{\"n\":1} {\"n\":2}", Prims.class));
        assertEquals("OK {\"n\":5,\"b\":true,\"l\":9}", read("{\"N\":1}", Prims.class));
    }

    @Test
    void constructorRulesAsJackson2() {
        Both both = mapper.readValue("{\"a\":1,\"b\":\"x\"}", Both.class);
        assertEquals("1/x", both.getA() + "/" + both.getB(), "costruttore vuoto + setter, come Jackson 2");
        assertEquals("{\"a\":1,\"b\":\"x\"}", json(both));
        assertEquals("{\"b\":\"x\",\"a\":1}", json(new Rev("x", 1)), "proprietà del costruttore per prime, come Jackson 2");
        Rev rev = mapper.readValue("{\"a\":1,\"b\":\"x\"}", Rev.class);
        assertEquals("1/x", rev.getA() + "/" + rev.getB());
        assertEquals("{\"z\":\"x\",\"a\":1}", json(new Rec("x", 1)));
        assertEquals(new Rec("x", 1), mapper.readValue("{\"a\":1,\"z\":\"x\"}", Rec.class));
    }

    @Test
    void requestsRejectedAsBefore() {
        assertEquals("FAIL", read("{\"ldt\":\"2026-12-07T10:15:30+01:00\"}", Times.class));
        assertEquals("FAIL", read("{\"ldt\":1765102530123}", Times.class));
        assertEquals("FAIL", read("{'n':1}", Prims.class));
        assertEquals("FAIL", read("{\"n\":1 /* c */}", Prims.class));
        assertEquals("FAIL", read("{\"action\":\"NOPE\"}", ComandHistoryEntry.class));
        assertEquals("FAIL", read("{\"action\":\"status\"}", ComandHistoryEntry.class));
        assertEquals("FAIL", read("{\"changes\":{}}", ComandHistoryEntry.class));
    }

    @Test
    void privateMappersKeepJackson2Defaults() {
        // gli ObjectMapper "privati" (LegacyJson.newMapper) come new ObjectMapper() di Jackson 2
        JsonMapper legacy = com.modules.common.utilities.LegacyJson.newMapper();
        assertEquals("{\"b\":1,\"a\":2}", legacy.writeValueAsString(new LinkedHashMap<>(Map.of("b", 1)) {{ put("a", 2); }}));
        assertThrows(Exception.class, () -> legacy.readValue("{\"zz\":1}", Prims.class), "campi sconosciuti rifiutati");
        assertEquals(0, legacy.readValue("{\"n\":null}", Prims.class).n);
        tools.jackson.databind.JsonNode n = legacy.readTree("{\"nul\":null,\"o\":{},\"s\":\"x\",\"i\":5}");
        assertEquals("null", com.modules.common.utilities.LegacyJson.text(n.get("nul")));
        assertEquals("", com.modules.common.utilities.LegacyJson.text(n.get("o")));
        assertEquals("x", com.modules.common.utilities.LegacyJson.text(n.get("s")));
        assertEquals("5", com.modules.common.utilities.LegacyJson.text(n.get("i")));
        assertNull(com.modules.common.utilities.LegacyJson.textValue(n.get("i")));
        assertEquals(0, n.get("s").asInt(0));
    }
}

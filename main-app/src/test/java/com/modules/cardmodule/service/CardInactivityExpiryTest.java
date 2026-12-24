package com.modules.cardmodule.service;

import com.modules.cardmodule.models.CardJpa;
import com.modules.cardmodule.models.LoyaltySettingsJpa;
import com.modules.cardmodule.repository.CardMovementRepository;
import com.modules.cardmodule.repository.CardRepository;
import com.modules.cardmodule.repository.LoyaltySettingsRepository;
import com.modules.cardmodule.requests.LoyaltySettingsDto;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Scadenza "Se inattiva": il conteggio parte da quando si attiva la regola, non dall'ultima visita di anni prima. */
class CardInactivityExpiryTest {

    private static final long AGENCY = 7L;

    private final LoyaltySettingsJpa settings = new LoyaltySettingsJpa(AGENCY);
    private CardMovementRepository movementRepository;
    private CardService service;
    private CardJpa card;
    private OffsetDateTime lastVisit;

    @BeforeEach
    void setUp() {
        CardRepository cardRepository = mock(CardRepository.class);
        movementRepository = mock(CardMovementRepository.class);
        LoyaltySettingsRepository settingsRepository = mock(LoyaltySettingsRepository.class);
        AuthenticatedUserProvider auth = mock(AuthenticatedUserProvider.class);
        when(auth.getAgencyId()).thenReturn(AGENCY);
        when(settingsRepository.findById(AGENCY)).thenReturn(Optional.of(settings));
        when(settingsRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        service = new CardService();
        ReflectionTestUtils.setField(service, "cardRepository", cardRepository);
        ReflectionTestUtils.setField(service, "cardMovementRepository", movementRepository);
        ReflectionTestUtils.setField(service, "loyaltySettingsRepository", settingsRepository);
        ReflectionTestUtils.setField(service, "authUserProvider", auth);

        lastVisit = OffsetDateTime.now().minusMonths(14);
        card = new CardJpa("ABC", true, 300, 0, 1, "u", AGENCY, OffsetDateTime.now().minusYears(2));
        card.setLastVisitAt(lastVisit);
        card.setLastActivityAt(lastVisit);
        when(cardRepository.findAllByIdAgencyAndDeleted(AGENCY, false)).thenReturn(List.of(card));
    }

    private void activate(String policy, Integer months) {
        service.updateSettings(new LoyaltySettingsDto(1.0, null, null, null, "POINTS", policy, null, null, months, null, null));
    }

    @Test
    void activatingTheRuleKeepsBalancesAndCountsFromToday() {
        activate("INACTIVITY", 6);
        OffsetDateTime now = OffsetDateTime.now();

        assertFalse(service.applyExpiry(card, settings, now.plusSeconds(5)));
        assertEquals(300, card.getActualValue());
        assertFalse(service.applyExpiry(card, settings, now.plusMonths(6).minusDays(1)));
        verifyNoInteractions(movementRepository);

        assertTrue(service.applyExpiry(card, settings, now.plusMonths(6).plusDays(1)));
        assertEquals(0, card.getActualValue());
    }

    @Test
    void activatingTheRuleDoesNotRewriteTheCard() {
        activate("INACTIVITY", 6);
        assertEquals(lastVisit, card.getLastVisitAt());
        assertEquals(lastVisit, card.getLastActivityAt());
    }

    @Test
    void shownExpiryDateFollowsTheActivation() {
        activate("INACTIVITY", 6);
        OffsetDateTime expires = CardService.nextExpiry(card, settings, OffsetDateTime.now());
        assertTrue(expires.isAfter(OffsetDateTime.now().plusMonths(6).minusMinutes(1)), String.valueOf(expires));
    }

    @Test
    void activityAfterTheActivationCountsAsUsual() {
        activate("INACTIVITY", 6);
        OffsetDateTime visit = OffsetDateTime.now().plusMonths(2);
        card.setLastActivityAt(visit);
        assertEquals(visit.plusMonths(6), CardService.nextExpiry(card, settings, visit));
    }

    @Test
    void shorteningTheMonthsAlsoCountsFromToday() {
        activate("INACTIVITY", 24);
        settings.setInactivitySince(OffsetDateTime.now().minusMonths(4)); // regola attiva da quattro mesi
        activate("INACTIVITY", 3);
        assertFalse(service.applyExpiry(card, settings, OffsetDateTime.now().plusSeconds(5)));
        assertEquals(300, card.getActualValue());
    }

    @Test
    void savingOtherSettingsDoesNotRestartTheCount() {
        activate("INACTIVITY", 6);
        OffsetDateTime since = OffsetDateTime.now().minusMonths(5);
        settings.setInactivitySince(since);
        activate("INACTIVITY", 6);
        assertEquals(since, settings.getInactivitySince());
    }

    @Test
    void rulesActivatedBeforeTheFieldKeepCountingFromTheLastActivity() {
        settings.setExpiryPolicy("INACTIVITY");
        settings.setInactivityMonths(6);
        assertTrue(service.applyExpiry(card, settings, OffsetDateTime.now()));
    }
}

package com.modules.authmodule.service;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.request.SignupAgency;
import com.modules.authmodule.request.SignupWaiter;
import com.modules.common.dto.StyleDto;
import com.modules.common.finders.FileUtils;
import com.modules.common.finders.StyleUtils;
import com.modules.common.email.EmailService;
import com.modules.common.utilities.Utilities;
import com.modules.mainapp.controller.UserController;
import com.modules.mainapp.security.CredentialEndpointGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Registrazione del locale e del personale: chi si registra sa perché non può, e non resta mai un account a metà. */
class SignupTest {

    private final UserRepository users = mock(UserRepository.class);
    private final AgencyRepository agencies = mock(AgencyRepository.class);
    private final FileUtils files = mock(FileUtils.class);
    private final StyleUtils styles = mock(StyleUtils.class);
    private final EmailService emails = mock(EmailService.class);
    private UserController controller;

    @BeforeEach
    void setUp() throws Exception {
        AuthService service = new AuthService(users, mock(PasswordEncoder.class));
        Utilities utilities = mock(Utilities.class);
        when(utilities.generateOtpEmailCode()).thenReturn("codice");
        ReflectionTestUtils.setField(service, "agencyRepository", agencies);
        ReflectionTestUtils.setField(service, "utilities", utilities);
        ReflectionTestUtils.setField(service, "fileUtils", files);
        ReflectionTestUtils.setField(service, "styleUtils", styles);
        ReflectionTestUtils.setField(service, "emailService", emails);
        when(emails.sendEmail(any(), any(), any())).thenReturn("SUCCESS");
        when(agencies.save(any())).thenAnswer(i -> { AgencyJpa a = i.getArgument(0); a.setId(7L); return a; });
        when(users.save(any())).thenAnswer(i -> { User u = i.getArgument(0); u.setId(100L); return u; });

        CredentialEndpointGuard guard = mock(CredentialEndpointGuard.class, RETURNS_DEEP_STUBS);
        when(guard.checkSignup(any(), any(), any()).allowed()).thenReturn(true);
        controller = new UserController();
        ReflectionTestUtils.setField(controller, "authService", service);
        ReflectionTestUtils.setField(controller, "credentialGuard", guard);
    }

    private static final MockMultipartFile LOGO = new MockMultipartFile("file", "logo.png", "image/png", new byte[]{1});

    private ResponseEntity<?> signup(String localname, MockMultipartFile logo) {
        SignupAgency s = new SignupAgency();
        s.setName("Anna");
        s.setSurname("Rossi");
        s.setEmail("anna@example.com");
        s.setPhone("3330000000");
        s.setPassword("Password#1");
        s.setLocalname(localname);
        return controller.signupAgency(s, logo, null, new MockHttpServletRequest());
    }

    private static void assertRefused(int status, String message, ResponseEntity<?> r) {
        assertEquals(status, r.getStatusCode().value());
        assertEquals(Map.of("message", message), r.getBody());
    }

    private void assertNothingCreated() {
        verify(agencies, never()).save(any());
        verify(users, never()).save(any());
        verifyNoInteractions(files, styles, emails);
    }

    @Test
    void archivioDelleImmaginiFermo_ilLocaleNasceSenzaLogoELEmailParte() throws Exception {
        when(files.uploadImageWithBucket(any(), anyLong(), anyLong(), any())).thenReturn(null);

        assertEquals(200, signup("Pizzeria Anna", LOGO).getStatusCode().value());

        ArgumentCaptor<StyleDto> style = ArgumentCaptor.forClass(StyleDto.class);
        verify(styles).saveNewStyle(style.capture(), eq(7L), eq(100L));
        assertEquals("Pizzeria Anna", style.getValue().getRestaurantName());
        verify(emails).sendEmail(any(), eq("AdminRegisterConfirm"), any());
    }

    @Test
    void localeNuovo_provaDi30GiorniESeiMesiDiBaseGratis() {
        assertEquals(200, signup("Pizzeria Anna", null).getStatusCode().value());
        ArgumentCaptor<AgencyJpa> saved = ArgumentCaptor.forClass(AgencyJpa.class);
        verify(agencies).save(saved.capture());
        assertTrue(saved.getValue().isTrial());
        long days = java.time.Duration.between(java.time.OffsetDateTime.now(), saved.getValue().getBaseFreeUntil()).toDays();
        assertTrue(days >= 180 && days <= 185, "giorni: " + days);
    }

    @Test
    void emailGiaRegistrata_409ConMessaggio_eNienteCreato() {
        when(users.findFirstByEmail("anna@example.com")).thenReturn(Optional.of(new User()));

        assertRefused(409, AuthService.EMAIL_TAKEN, signup("Pizzeria Anna", LOGO));
        assertNothingCreated();
    }

    /** Doppio tocco sul pulsante: la seconda passa il primo controllo, la ferma il vincolo del database. */
    @Test
    void stessaEmailNelloStessoMomento_409() {
        doThrow(new DataIntegrityViolationException("users_email_key", new SQLException("", "23505"))).when(users).save(any());

        assertRefused(409, AuthService.EMAIL_TAKEN, signup("Pizzeria Anna", LOGO));

        // un altro errore del database (testo troppo lungo) non è un'email già usata
        doThrow(new DataIntegrityViolationException("", new SQLException("", "22001"))).when(users).save(any());
        assertThrows(DataIntegrityViolationException.class, () -> signup("Pizzeria Anna", LOGO));
        verifyNoInteractions(files, styles, emails);
    }

    @Test
    void nomeRiservato_400ConMessaggio_eNienteCreato() {
        for (String name : new String[]{"login", "Login ", "menu-digitale"}) {
            assertRefused(400, AuthService.RESERVED_NAME, signup(name, null));
        }
        assertNothingCreated();
    }

    /** Un errore a metà va rilanciato: è quello che fa annullare la transazione (prima tornava "false" e restava tutto). */
    @Test
    void erroreImprevisto_nonDiventaUnaRispostaNormale() {
        when(styles.saveNewStyle(any(), anyLong(), anyLong())).thenThrow(new IllegalStateException("boom"));
        assertThrows(IllegalStateException.class, () -> signup("Pizzeria Anna", null));
    }

    @Test
    void personale_emailGiaRegistrata_409ConMessaggio() {
        AgencyJpa agency = new AgencyJpa("Pizzeria", "pizzeria", "invito", "titolari");
        agency.setId(7L);
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        when(users.findFirstByEmail("luca@example.com")).thenReturn(Optional.of(new User()));
        SignupWaiter s = new SignupWaiter();
        s.setIdAgency(7L);
        s.setCode("invito");
        s.setEmail("luca@example.com");
        s.setPassword("Password#1");

        assertRefused(409, AuthService.EMAIL_TAKEN, controller.signupAgency(s, new MockHttpServletRequest()));
        verify(users, never()).save(any());
    }
}

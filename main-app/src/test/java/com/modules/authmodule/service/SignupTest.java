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
import org.mockito.InOrder;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.sql.SQLException;
import java.time.Duration;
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
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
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
        when(emails.sendEmail(any(), any(), any())).thenReturn("SUCCESS");
        when(agencies.save(any())).thenAnswer(i -> { AgencyJpa a = i.getArgument(0); a.setId(7L); return a; });
        when(users.save(any())).thenAnswer(i -> { User u = i.getArgument(0); u.setId(100L); return u; });

        CredentialEndpointGuard guard = mock(CredentialEndpointGuard.class, RETURNS_DEEP_STUBS);
        when(guard.checkSignup(any(), any(), any()).allowed()).thenReturn(true);
        controller = new UserController();
        // con le transazioni vere di @Transactional: si vede quando si chiudono
        when(transactions.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        ProxyFactory proxy = new ProxyFactory(service);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        ReflectionTestUtils.setField(controller, "authService", proxy.getProxy());
        ReflectionTestUtils.setField(controller, "credentialGuard", guard);
        ConfirmationEmailService confirmation = new ConfirmationEmailService(emails, "https://app.example.com", 1);
        ReflectionTestUtils.setField(controller, "confirmationEmails", confirmation);
        UserService userService = new UserService(mock(PasswordEncoder.class));
        ReflectionTestUtils.setField(userService, "userRepository", users);
        ReflectionTestUtils.setField(userService, "utilities", utilities);
        ReflectionTestUtils.setField(userService, "confirmationEmails", confirmation);
        ReflectionTestUtils.setField(controller, "userService", userService);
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

    // ── Email di conferma ────────────────────────────────────────────────────

    private ResponseEntity<?> signupStaff() {
        AgencyJpa agency = new AgencyJpa("Pizzeria", "pizzeria", "invito", "titolari");
        agency.setId(7L);
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        SignupWaiter s = new SignupWaiter();
        s.setIdAgency(7L);
        s.setCode("invito");
        s.setFirstName("Luca");
        s.setLastName("Bianchi");
        s.setEmail("luca@example.com");
        s.setPassword("Password#1");
        return controller.signupAgency(s, new MockHttpServletRequest());
    }

    private static void assertCreated(Object body, ResponseEntity<?> r) {
        assertEquals(200, r.getStatusCode().value());
        assertEquals(body, r.getBody());
    }

    @Test
    void emailPartita_rispondeComeSempre_eATransazioneChiusa() {
        assertCreated(true, signup("Pizzeria Anna", null));

        InOrder order = inOrder(transactions, emails);
        order.verify(transactions).commit(any());
        order.verify(emails).sendEmail(argThat(e -> "anna@example.com".equals(e.getTo())), eq("AdminRegisterConfirm"),
                argThat(v -> "https://app.example.com/confirmAccount/100/codice".equals(v.get("confermaUrl"))));

        assertCreated(true, signupStaff());
        verify(emails).sendEmail(any(), eq("WaiterRegisterConfirm"), any());
    }

    @Test
    void emailNonPartita_lAccountRestaMaChiSiRegistraLoSa() {
        when(emails.sendEmail(any(), any(), any())).thenReturn("Errore invio email");
        assertCreated(Map.of("emailSent", false), signup("Pizzeria Anna", null));
        assertCreated(Map.of("emailSent", false), signupStaff());

        when(emails.sendEmail(any(), any(), any())).thenThrow(new IllegalStateException("boom"));
        assertCreated(Map.of("emailSent", false), signup("Pizzeria Anna", null));
        verify(users, times(3)).save(any());
        verify(transactions, times(3)).commit(any());
        verify(transactions, never()).rollback(any());
    }

    /** Il server di posta non risponde: chi si registra non aspetta all'infinito. */
    @Test
    void postaFerma_siAspettaPoco() {
        when(emails.sendEmail(any(), any(), any())).thenAnswer(i -> { Thread.sleep(60_000); return "SUCCESS"; });
        assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                assertCreated(Map.of("emailSent", false), signup("Pizzeria Anna", null)));
    }

    @Test
    void nuovoLink_diceSeNonEPartito() {
        User user = new User();
        user.setId(100L);
        user.setRole("ROLE_WAITER");
        user.setEmail("luca@example.com");
        when(users.findByIdAndGeneralOtpAndEmailConfirmedAndDeleted(100L, "x", false, false)).thenReturn(Optional.of(user));

        assertEquals(200, controller.resendEmailVerification(100L, "x").getStatusCode().value());
        verify(emails).sendEmail(any(), eq("WaiterRegisterConfirm"), any());

        when(emails.sendEmail(any(), any(), any())).thenReturn("Errore invio email");
        assertRefused(503, ConfirmationEmailService.NOT_SENT, controller.resendEmailVerification(100L, "x"));
    }
}

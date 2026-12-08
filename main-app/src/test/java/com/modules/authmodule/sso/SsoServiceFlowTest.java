package com.modules.authmodule.sso;

import com.modules.authmodule.model.SsoSession;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.service.AuthService;
import com.modules.common.model.enums.Role;
import com.modules.common.responses.AuthResponse;
import com.modules.common.responses.DataResponse;
import com.modules.servletconfiguration.security.JwtService;
import com.modules.servletconfiguration.security.SuperadminTestSupport;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Accesso con Account Axiom dall'inizio alla fine contro un provider OIDC finto: login → ritorno → codice monouso →
 * risposta di login, per il sito e per l'app, più gli errori del ritorno e il logout.
 */
class SsoServiceFlowTest {
    private static final FakeOidcProvider FAKE = new FakeOidcProvider();
    private static final String WEB = "https://dineup.axiomgroup.it";
    private static final String CALLBACK = "https://dineup.axiomgroup.it/api/auth/public/sso/callback";

    private SsoService service;
    private SsoAccountService accounts;
    private SsoSessionService sessions;
    private UserRepository users;
    private AuthService authService;
    private JwtService jwt;
    private User owner;

    @AfterAll
    static void stop() {
        FAKE.close();
    }

    @BeforeEach
    void setUp() {
        SsoConfig config = new SsoConfig(true, FAKE.issuer(), FakeOidcProvider.CLIENT_ID, FakeOidcProvider.CLIENT_SECRET,
                CALLBACK, WEB, false);
        accounts = mock(SsoAccountService.class);
        sessions = mock(SsoSessionService.class);
        users = mock(UserRepository.class);
        authService = mock(AuthService.class);
        jwt = SuperadminTestSupport.jwtService();
        service = new SsoService();
        ReflectionTestUtils.setField(service, "config", config);
        ReflectionTestUtils.setField(service, "provider", new OidcProvider(config));
        ReflectionTestUtils.setField(service, "stateStore", new SsoStateStore());
        ReflectionTestUtils.setField(service, "codeStore", new SsoCodeStore());
        ReflectionTestUtils.setField(service, "accountService", accounts);
        ReflectionTestUtils.setField(service, "sessionService", sessions);
        ReflectionTestUtils.setField(service, "userRepository", users);
        ReflectionTestUtils.setField(service, "authService", authService);
        ReflectionTestUtils.setField(service, "jwtService", jwt);
        ReflectionTestUtils.setField(service, "jwtExpiration", SuperadminTestSupport.JWT_EXPIRATION);

        owner = new User("pizzeria", "Mario", "Rossi", "owner@pizzeria.it", "hash", Role.ROLE_ADMIN, 7L, null, null, null, true);
        owner.setId(42L);
        owner.setEmailConfirmed(true);
        when(users.findByIdAndDeleted(42L, false)).thenReturn(Optional.of(owner));
        when(accounts.resolveAndLink(any())).thenReturn(owner);
        SsoSession session = new SsoSession(owner, "sid-1", "id.token", null, null);
        session.setId(5L);
        when(sessions.create(any(), anyString(), anyString(), any())).thenReturn(session);
    }

    /** Login avviato: parametri dell'URL di Keycloak e cookie dello state. */
    private record Started(Map<String, String> query, String cookie) {
        String state() {
            return query.get("state");
        }
    }

    private Started start(String client, String from, boolean silent) {
        MockHttpServletResponse response = new MockHttpServletResponse();
        String url = service.startLogin(SsoService.Client.parse(client), from, silent, new MockHttpServletRequest(), response);
        assertThat(url).startsWith(FAKE.issuer() + "/protocol/openid-connect/auth?");
        Map<String, String> query = UriComponentsBuilder.fromUriString(url).build().getQueryParams().toSingleValueMap();
        query.replaceAll((k, v) -> URLDecoder.decode(v, StandardCharsets.UTF_8));
        String setCookie = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).contains(SsoService.STATE_COOKIE + "=").contains(query.get("state"))
                .contains("HttpOnly").contains("Path=/api/auth/public/sso").contains("SameSite=Lax");
        String cookieValue = setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
        return new Started(query, cookieValue);
    }

    private void grant(String code, Started s, List<String> roles) {
        FAKE.authorize(code, new FakeOidcProvider.Grant(s.query().get("nonce"), s.query().get("code_challenge"),
                FAKE.idClaims("sub-1", "Owner@Pizzeria.it", true, s.query().get("nonce"), "sid-1"),
                FAKE.accessClaims("sub-1", "sid-1", roles)));
    }

    private String callback(String code, String state, String error, String cookie) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (cookie != null) {
            request.setCookies(new Cookie(SsoService.STATE_COOKIE, cookie));
        }
        return service.callback(code, state, error, request, new MockHttpServletResponse());
    }

    private static String param(String url, String name) {
        String v = UriComponentsBuilder.fromUriString(url).build().getQueryParams().getFirst(name);
        return v == null ? null : URLDecoder.decode(v, StandardCharsets.UTF_8);
    }

    private AuthResponse ok(String token) {
        return new AuthResponse(200, "Pizzeria", "Mario", "Rossi", "owner@pizzeria.it", token, 7L, true, 1L, 1);
    }

    @Test
    void webLoginEndsWithASingleUseCodeOnTheSite() {
        String token = jwt.generateSsoToken(com.modules.authmodule.service.AuthService.toDto(owner), new JwtService.SsoClaims(5L, "sid-1"));
        when(authService.authenticatedLogin(eq(owner), any())).thenReturn(new DataResponse<>(token, ok(token)));

        Started s = start("web", "/pizzeria/sala?t=3", false);
        assertThat(s.query()).containsEntry("redirect_uri", CALLBACK)
                .containsEntry("client_id", FakeOidcProvider.CLIENT_ID).containsEntry("code_challenge_method", "S256")
                .doesNotContainKey("prompt");
        grant("code-1", s, List.of("OWNER", "offline_access"));

        String back = callback("code-1", s.state(), null, s.cookie());

        assertThat(back).startsWith(WEB + "/sso/callback?code=");
        assertThat(param(back, "from")).isEqualTo("/pizzeria/sala?t=3");
        ArgumentCaptor<SsoIdentity> identity = ArgumentCaptor.forClass(SsoIdentity.class);
        verify(accounts).resolveAndLink(identity.capture());
        assertThat(identity.getValue().subject()).isEqualTo("sub-1");
        assertThat(identity.getValue().email()).isEqualTo("owner@pizzeria.it");
        assertThat(identity.getValue().roles()).containsExactly("OWNER");
        verify(sessions).create(eq(owner), eq("sid-1"), anyString(), any(Instant.class));

        String code = param(back, "code");
        AuthResponse auth = service.exchange(code);
        assertThat(auth.getStatus()).isEqualTo(200);
        ArgumentCaptor<JwtService.SsoClaims> sso = ArgumentCaptor.forClass(JwtService.SsoClaims.class);
        verify(authService).authenticatedLogin(eq(owner), sso.capture());
        assertThat(sso.getValue()).isEqualTo(new JwtService.SsoClaims(5L, "sid-1"));
        // La sessione dura quanto il token emesso
        verify(sessions).extend(eq(5L), any(Instant.class));
        // Il codice vale una volta sola
        assertThatThrownBy(() -> service.exchange(code)).isInstanceOf(SsoService.InvalidCodeException.class);
    }

    @Test
    void appLoginReturnsToTheAppScheme() {
        Started s = start("app", null, false);
        assertThat(s.cookie()).startsWith("app.");
        grant("code-a", s, List.of("OWNER"));

        String back = callback("code-a", s.state(), null, s.cookie());

        assertThat(back).startsWith("dineupsala://sso?code=");
        assertThat(param(back, "code")).isNotBlank();
        assertThat(back).doesNotContain("from=");
    }

    @Test
    void errorsGoBackToTheRightClient() {
        when(accounts.resolveAndLink(any())).thenThrow(new SsoException(SsoException.NOT_LINKED, "nessun utente"));
        Started web = start("web", "/", false);
        grant("code-w", web, List.of("OWNER"));
        assertThat(callback("code-w", web.state(), null, web.cookie())).isEqualTo(WEB + "/login?sso_error=not_linked");

        Started app = start("app", null, false);
        grant("code-p", app, List.of("OWNER"));
        assertThat(callback("code-p", app.state(), null, app.cookie())).isEqualTo("dineupsala://sso?error=not_linked");
        verify(sessions, never()).create(any(), any(), any(), any());
    }

    @Test
    void noAccessAndDisabledCodes() {
        when(accounts.resolveAndLink(any()))
                .thenThrow(new SsoException(SsoException.NO_ACCESS, "ruolo"))
                .thenThrow(new SsoException(SsoException.DISABLED, "bloccato"));
        Started a = start("web", "/", false);
        grant("code-n", a, List.of());
        assertThat(callback("code-n", a.state(), null, a.cookie())).isEqualTo(WEB + "/login?sso_error=no_access");
        Started b = start("app", null, false);
        grant("code-d", b, List.of("OWNER"));
        assertThat(callback("code-d", b.state(), null, b.cookie())).isEqualTo("dineupsala://sso?error=disabled");
    }

    @Test
    void stateMustBelongToThisBrowser() {
        Started s = start("web", "/", false);
        grant("code-x", s, List.of("OWNER"));

        // Senza il cookie dello state (link aperto in un altro browser) l'accesso non parte
        assertThat(callback("code-x", s.state(), null, null)).isEqualTo(WEB + "/login?sso_error=failed");
        // Lo state è già consumato: nemmeno con il cookie giusto
        assertThat(callback("code-x", s.state(), null, s.cookie())).isEqualTo(WEB + "/login?sso_error=failed");
        // State sconosciuto con il cookie dell'app: errore nell'app
        assertThat(callback("code-x", "sconosciuto", null, "app.sconosciuto")).isEqualTo("dineupsala://sso?error=failed");
        // Cookie di un altro login
        Started other = start("web", "/", false);
        assertThat(callback("code-x", other.state(), null, "web.altro-state")).isEqualTo(WEB + "/login?sso_error=failed");
        verify(accounts, never()).resolveAndLink(any());
    }

    @Test
    void silentAttemptWithoutKeycloakSessionAsksForLogin() {
        Started s = start("web", "/", true);
        assertThat(s.query()).containsEntry("prompt", "none");
        assertThat(callback(null, s.state(), "login_required", s.cookie())).isEqualTo(WEB + "/login?sso_error=login_required");

        Started app = start("app", null, true);
        assertThat(callback(null, app.state(), "login_required", app.cookie())).isEqualTo("dineupsala://sso?error=login_required");

        // Errore del provider su un login non silenzioso: failed
        Started n = start("web", "/", false);
        assertThat(callback(null, n.state(), "access_denied", n.cookie())).isEqualTo(WEB + "/login?sso_error=failed");
    }

    @Test
    void exchangeWithoutTokenRevokesTheSession() {
        // Cameriere non ancora approvato: 406 come il login con password, sessione SSO chiusa
        when(authService.authenticatedLogin(eq(owner), any())).thenReturn(new DataResponse<>("",
                new AuthResponse(406, "-1", "-1", "-1", "-1", "-1", -1, false, null, 1)));
        Started s = start("app", null, false);
        grant("code-406", s, List.of("WAITER"));
        String code = param(callback("code-406", s.state(), null, s.cookie()), "code");

        assertThat(service.exchange(code).getStatus()).isEqualTo(406);
        verify(sessions).revoke(5L);
        verify(sessions, never()).extend(anyLong(), any());
    }

    @Test
    void exchangeOfUnknownCodeFails() {
        assertThatThrownBy(() -> service.exchange("non-esiste")).isInstanceOf(SsoService.InvalidCodeException.class);
        assertThatThrownBy(() -> service.exchange(null)).isInstanceOf(SsoService.InvalidCodeException.class);
    }

    @Test
    void localLogoutRevokesTheSessionAndReturnsToTheSite() {
        when(sessions.idToken(5L)).thenReturn("id.token");

        String url = service.localLogout(new JwtService.SsoClaims(5L, "sid-1"));

        verify(sessions).revoke(5L);
        assertThat(url).startsWith(FAKE.issuer() + "/protocol/openid-connect/logout?");
        assertThat(param(url, "post_logout_redirect_uri")).isEqualTo(WEB + "/login");
        assertThat(param(url, "id_token_hint")).isEqualTo("id.token");
    }

    @Test
    void backchannelLogoutRevokesBySidAndSubject() {
        when(sessions.revokeByProvider("sid-1", "sub-1")).thenReturn(2);
        assertThat(service.backchannelLogout(FAKE.sign(FAKE.logoutClaims("sub-1", "sid-1")))).isEqualTo(2);
        assertThatThrownBy(() -> service.backchannelLogout("non-valido")).isInstanceOf(SsoService.InvalidCodeException.class);
        assertThatThrownBy(() -> service.backchannelLogout(null)).isInstanceOf(SsoService.InvalidCodeException.class);
    }

    @Test
    void everythingIs404WhenDisabled() {
        ReflectionTestUtils.setField(service, "config", new SsoConfig(false, FAKE.issuer(), "digitalmenu", "s", CALLBACK, WEB, false));
        assertThat(service.enabled()).isFalse();
        assertThatThrownBy(() -> service.startLogin(SsoService.Client.WEB, "/", false, new MockHttpServletRequest(),
                new MockHttpServletResponse())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> callback("c", "s", null, null)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.exchange("c")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.backchannelLogout("t")).isInstanceOf(ResponseStatusException.class);
        // Un token SSO emesso prima dello spegnimento: sessione revocata, nessun URL di Keycloak
        assertThat(service.localLogout(new JwtService.SsoClaims(5L, "sid-1"))).isNull();
        verify(sessions).revoke(5L);
    }
}

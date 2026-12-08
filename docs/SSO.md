# Accedi con Account Axiom (SSO Keycloak)

Nel login del sito e dell'app **DineUp Sala** compare **"Accedi con Account Axiom"** accanto a email e password, che
restano invariati. Il backend (main-app) fa il login con Keycloak (realm `axiom`, client confidenziale `digitalmenu`,
authorization code + PKCE S256, state e nonce), poi emette il **suo** JWT come per il login con password e lo consegna
al client con un **codice monouso** (60 s, una volta sola): il token non passa mai in un URL.

**Spento di default**: finché il container non riceve `AXIOM_SSO_ENABLED=true` con issuer, client id, secret e redirect
URI, `config` risponde `{"enabled": false}`, gli altri endpoint 404 e nulla cambia.

## Chi può entrare

L'SSO **non crea utenti**: gli utenti appartengono a un locale e restano quelli di DineUp. Per abilitare una persona:

1. su Account Axiom va messa nel gruppo **`/app-digitalmenu/<RUOLO>`** corrispondente al suo ruolo in DineUp;
2. il suo Account Axiom deve avere la **stessa email** (verificata) dell'utente DineUp.

| Gruppo Keycloak (ruolo del client) | Ruolo DineUp (`users.role`) |
|---|---|
| `/app-digitalmenu/SUPERADMIN` | `ROLE_SUPERADMIN` |
| `/app-digitalmenu/OWNER` | `ROLE_ADMIN` (titolare) |
| `/app-digitalmenu/WAITER` | `ROLE_WAITER` (cameriere) |

Al primo accesso l'Account Axiom viene **collegato** all'utente (`users.sso_subject` = `sub` di Keycloak); dagli accessi
successivi si riconosce per `sub`, anche se l'email cambia. Regole:

- utente collegato a quel `sub` e non eliminato → entra;
- altrimenti, solo con `email_verified=true`, l'utente con la stessa email (maiuscole/minuscole ignorate) non collegato a
  un altro Account Axiom → viene collegato;
- il ruolo dell'utente DineUp deve essere concesso da uno dei suoi ruoli Keycloak (corrispondenza esatta della tabella:
  un OWNER non entra come cameriere). Ruolo, email e dati dell'utente non vengono mai modificati da Keycloak;
- **rider** (`ROLE_DELIVERY`) e altri ruoli: mai via SSO (usano email e password).

Esiti negativi (`sso_error` sul sito, `error` nell'app):

| Codice | Quando |
|---|---|
| `no_access` | nessun ruolo DineUp su Account Axiom, o ruolo che non corrisponde a quello dell'utente (rider compresi) |
| `not_linked` | nessun utente DineUp collegato e nessuno con la stessa email verificata |
| `disabled` | utente eliminato, locale eliminato o bloccato (abbonamento sospeso/cancellato) |
| `login_required` | tentativo silenzioso (`silent=1`) senza sessione su Account Axiom |
| `failed` | tutto il resto (state scaduto o aperto in un altro browser, errore di Keycloak, utente già collegato a un altro Account Axiom, più utenti con la stessa email...) |

Email non confermata e camerieri non ancora approvati dal titolare ricevono allo scambio del codice le stesse risposte
del login con password (status 408 e 406 nel corpo), che sito e app già gestiscono.

Quando un utente viene eliminato (`deleteWaiter`, `closeAccount`) `sso_subject` viene azzerato.

## Endpoint

Tutti sotto `/api/auth/public/sso` (pubblici), 404 con l'SSO spento tranne `config`.

| Metodo e percorso | Risposta |
|---|---|
| `GET config` | `{"enabled": true\|false}`, sempre 200 |
| `GET login?client=web\|app&from=<percorso>&silent=0\|1` | 302 verso Keycloak. `client` sconosciuto = `web`. `from` solo percorsi interni (niente `//`, schema, `\`, `..`; `/login`, `/signup`, `/sso/...` → `/`). Lo state è legato al browser con il cookie HttpOnly `dm_sso_state` (anche per l'app: il browser di sistema conserva i cookie per la sessione di autenticazione) |
| `GET callback` | ritorno da Keycloak, 302 verso: sito `<web>/sso/callback?code=…&from=…`, errori `<web>/login?sso_error=<codice>`; app `dineupsala://sso?code=…`, errori `dineupsala://sso?error=<codice>` |
| `POST exchange` `{"code": "…"}` | **identica a `POST /api/login`** (stesso JSON `AuthResponse`, status HTTP 200 con `status` 200/402/406/408 nel corpo). Codice non valido, scaduto o già usato: HTTP 400 con il messaggio in testo come gli altri errori. `Cache-Control: no-store` |
| `POST backchannel-logout` (form `logout_token`) | OIDC Back-Channel Logout chiamato da Keycloak: revoca le sessioni di quel `sid`/`sub`. 200 o 400 |

E `POST /api/auth/logout` (Bearer obbligatorio) → `{"ssoLogoutUrl": "…"}`: per un accesso SSO revoca la sessione e
restituisce l'URL di logout di Keycloak (con `id_token_hint`, ritorno su `<web>/login`); `null` per il login con password.

## Token e sessioni

- Il JWT è quello di sempre (HS256, `sub` = username, `email`, `id`), più `sso_session` e `sso_sid` **solo** per gli
  accessi SSO. I token del login con password non cambiano.
- Ogni accesso SSO apre una riga in `sso_session` (dura quanto il token). `JwtRequestFilter` rifiuta con 401 un token SSO
  la cui sessione è revocata o scaduta (cache di 30 s per istanza; le revoche della stessa istanza valgono subito).
- Il rinnovo da `/api/user/check` mantiene i claim SSO e allunga la sessione; se la sessione è chiusa il token non viene
  rinnovato.
- Uscita dall'app → sessione revocata e logout da Account Axiom; logout da Account Axiom (back-channel) → i token SSO di
  quella sessione smettono di funzionare su main-app.
- **webflux (SSE)** accetta i token SSO (i claim in più sono ignorati) ma **non** controlla la revoca della sessione: una
  connessione SSE aperta resta attiva fino alla scadenza del token o finché il client non esce/ricarica (tutte le
  chiamate REST passano da main-app e ricevono 401).
- State dei login in corso e codici monouso sono in memoria: va bene con una sola istanza di main-app.
- `users.sso_subject` (nullable, unique) e la tabella `sso_session` le crea Hibernate all'avvio (`JpaConf`,
  `generateDdl`). Nessuna migrazione manuale.

## Configurazione

Variabili d'ambiente del container **main-app** (mappate su `app.sso.*` da `LegacyPropertiesEnvironmentPostProcessor`;
le `app.sso.*` scritte in `application.properties` hanno la precedenza):

| Variabile | Property | Note |
|---|---|---|
| `AXIOM_SSO_ENABLED` | `app.sso.enabled` | `true` per attivare (default `false`) |
| `AXIOM_SSO_ISSUER` | `app.sso.issuer` | issuer del realm |
| `AXIOM_SSO_CLIENT_ID` | `app.sso.client-id` | default `digitalmenu` |
| `AXIOM_SSO_CLIENT_SECRET` | `app.sso.client-secret` | `KC_CLIENT_DIGITALMENU_SECRET` di Account Axiom. Mai nei log né nel repository |
| `AXIOM_SSO_REDIRECT_URI` | `app.sso.redirect-uri` | `<API pubblica>/api/auth/public/sso/callback`, uguale al redirect del client Keycloak |
| `AXIOM_SSO_WEB_URL` | `app.sso.web-url` | sito di DineUp; vuoto = `client.url` |
| `AXIOM_SSO_ALLOW_INSECURE_HTTP` | `app.sso.allow-insecure-http` | solo sviluppo: issuer `http://` verso un host non locale (es. `http://keycloak:8080` in docker compose). `localhost`/`127.*` sono sempre ammessi |

Un issuer `http://` verso un host remoto senza `AXIOM_SSO_ALLOW_INSECURE_HTTP` lascia l'SSO spento (errore nel log).
All'avvio il log dice `Accesso con Account Axiom attivo (...)` oppure perché è rimasto spento.

### Locale

```
AXIOM_SSO_ENABLED=true
AXIOM_SSO_ISSUER=http://localhost:8180/realms/axiom
AXIOM_SSO_CLIENT_ID=digitalmenu
AXIOM_SSO_CLIENT_SECRET=<KC_CLIENT_DIGITALMENU_SECRET del .env di account>
AXIOM_SSO_REDIRECT_URI=http://localhost:8085/api/auth/public/sso/callback
AXIOM_SSO_WEB_URL=http://localhost:3000
```

### Staging

```
AXIOM_SSO_ENABLED=true
AXIOM_SSO_ISSUER=<issuer di Account Axiom di staging>/realms/axiom
AXIOM_SSO_CLIENT_ID=digitalmenu
AXIOM_SSO_CLIENT_SECRET=<secret del client digitalmenu di staging>
AXIOM_SSO_REDIRECT_URI=<indirizzo di DineUp su staging>/api/auth/public/sso/callback
AXIOM_SSO_WEB_URL=<indirizzo di DineUp su staging>
```

### Produzione

```
AXIOM_SSO_ENABLED=true
AXIOM_SSO_ISSUER=https://account.axiomgroup.it/realms/axiom
AXIOM_SSO_CLIENT_ID=digitalmenu
AXIOM_SSO_CLIENT_SECRET=<KC_CLIENT_DIGITALMENU_SECRET, dal vault>
AXIOM_SSO_REDIRECT_URI=https://dineup.axiomgroup.it/api/auth/public/sso/callback
AXIOM_SSO_WEB_URL=https://dineup.axiomgroup.it
```

Client Keycloak (repo `account`, `docs/DEPLOY.md` "Creare il client digitalmenu (DineUp)"): redirect
`<API>/api/auth/public/sso/callback`, back-channel logout `<API>/api/auth/public/sso/backchannel-logout` (raggiungibile
da Keycloak), post logout `<web>/*`. L'app non ha un redirect suo in Keycloak: torna con `dineupsala://sso` dal backend.

### Verifica dopo l'attivazione

- [ ] `GET /api/auth/public/sso/config` → `{"enabled":true}`.
- [ ] Titolare nel gruppo `/app-digitalmenu/OWNER` con la stessa email: dal sito entra e arriva in dashboard;
      `users.sso_subject` valorizzato.
- [ ] Persona senza gruppo → `sso_error=no_access`; email non presente in DineUp → `not_linked`.
- [ ] "Esci" dal sito → passa dalla pagina di logout di Account Axiom e torna su `/login`.
- [ ] Logout da Account Axiom (altra scheda) → la dashboard riceve 401 entro 30 s.
- [ ] App DineUp Sala: "Accedi con Account Axiom" torna nell'app ed entra.

## Codice e test

`main-app/src/main/java/com/modules/authmodule/sso/` (`SsoService`, `OidcProvider` su `AxiomOidcClient` di
axiom-auth-starter, `SsoConfig`, `SsoIdentity`, `SsoAccountService`, `SsoStateStore`, `SsoCodeStore`,
`SsoSessionService`), `SsoController` e `AuthController` (logout) in `mainapp/controller`, `AuthService.authenticatedLogin`
/ `loginResponse` condivisi con il login con password.

Test: `authmodule/sso/*` (provider OIDC finto con JWKS e PKCE, ruoli, collegamento degli account, store, flusso completo
sito/app, sessioni), `SsoExchangeMatchesPasswordLoginTest` (lo scambio dà lo stesso JSON e status di `/api/login`),
`AuthServiceSsoRenewalTest`, `JwtRequestFilterSsoTest`, e in webflux `LegacyJwtCompatibilityTest.ssoTokenIsAccepted`.

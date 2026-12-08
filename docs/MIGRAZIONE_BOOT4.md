# Migrazione a Java 25 / Spring Boot 4.2 / axiom-common 2.2.0

| | Prima | Dopo |
|---|---|---|
| Java | 17 (webflux compilato per 18) | **25 LTS** (Docker: Temurin 25) |
| Spring Boot | common 3.1.5, main-app e webflux 3.4.1 (parent diversi) | **4.2.0** per tutti, un solo parent (il `pom.xml` radice) |
| Reactor Maven | common + main-app | common + main-app + **webflux-module** |
| JSON | Jackson 2 | **Jackson 3** con i default di Jackson 2 (vedi sotto) |
| S3 / Backblaze B2 | AWS SDK 2.25 | AWS SDK **2.59** con checksum "solo se richiesti" |
| JWT | jjwt 0.12.5 | jjwt 0.13 tramite `AxiomJwtService` (token identici) |

Obiettivo: **nessun cambiamento visibile** a web, app Expo e SSE di webflux. Stessi endpoint, stesso JSON, i token già
emessi restano validi e i dati cifrati già salvati si leggono senza migrazioni.

## Cosa cambia per il deploy

1. **Token GitHub per la build** (nuovo, obbligatorio): le librerie `com.axiomgroup:axiom-*` stanno su GitHub Packages.
   Serve un token con permesso `read:packages`, passato come build-arg a entrambi i Dockerfile:
   ```bash
   docker build --build-arg GITHUB_TOKEN=ghp_... -f Dockerfile .
   docker build --build-arg GITHUB_TOKEN=ghp_... -f Dockerfile.webflux .
   ```
   Con docker compose (repo DigitalmenuFrontend), per i servizi `backend` e `webflux`:
   ```yaml
   build:
     context: ../DigitalmenuBackend
     dockerfile: Dockerfile          # Dockerfile.webflux per webflux
     args:
       GITHUB_TOKEN: ${GITHUB_TOKEN}
   ```
   e `GITHUB_TOKEN=...` nel `.env` del server. Il token resta nello stage di build, non nell'immagine finale.
   In locale basta il server `github` in `~/.m2/settings.xml`.
2. **Immagini**: build con `maven:3.9-eclipse-temurin-25`; runtime `eclipse-temurin:25-jre` (Ubuntu/glibc, necessario
   per libwebp di webp-imageio) per main-app e `eclipse-temurin:25-jre-alpine` per webflux. main-app parte con
   `--enable-native-access=ALL-UNNAMED` (JNI di libwebp, altrimenti avviso all'avvio). L'immagine Temurin 25 non ha
   più `wget`/`curl`: il Dockerfile di main-app li reinstalla (servono alle diagnostiche di SERVER_DEPLOY.md).
3. **application.properties dei server: nessuna modifica obbligatoria.** Le chiavi rinominate da Boot 4 vengono
   riportate sui nuovi nomi dal codice (`common/.../config/LegacyPropertiesEnvironmentPostProcessor`), con la
   precedenza più bassa:
   - `spring.data.mongodb.uri` / `SPRING_DATA_MONGODB_URI` → `spring.mongodb.uri` (idem host, port, database,
     username, password, ... se mai usate);
   - `jwt.application.jwt_expiration` → `axiom.auth.jwt.expiration-ms`,
     `jwt.application.jwt_expiration_check` → `axiom.auth.jwt.renewal-threshold-ms`;
   - `spring.servlet.multipart.max-file-size` → `axiom.security.upload.max-bytes`.
   - `server.forward-headers-strategy` in Boot 4.2 è deprecata (nuovo nome `server.request.header.forwarded.strategy`)
     ma funziona ancora: `SERVER_FORWARD_HEADERS_STRATEGY=framework` del compose va bene così.
4. **Email** (consigliato): il mittente non è più l'indirizzo Gmail scritto nel codice. Ora è `axiom.mail.from`
   (variabile `AXIOM_MAIL_FROM`), es. `Nome mittente <noreply@dominio.it>`; se vuota si usa `spring.mail.username`.
   Per passare a Zoho bastano le `spring.mail.*` (vedi `deploy/config/main-app.application.properties.example`):
   `smtp.zoho.eu`, porta 587 + STARTTLS, password specifica per l'applicazione. Il mittente deve essere la casella
   stessa o un suo alias autorizzato.
5. **Database**: nessuna migrazione. `JpaConf` crea l'EntityManagerFactory come prima (`generateDdl=true` = Hibernate
   `update`); `spring.jpa.properties.hibernate.dialect` non è letta da `JpaConf` (Hibernate 7 rileva PostgreSQL).

### Checklist

- [ ] Backup Postgres + Mongo (docs/SERVER_DEPLOY.md §backup).
- [ ] Token GitHub `read:packages` in `.env` (`GITHUB_TOKEN`) e `build.args` nel docker-compose per backend e webflux.
- [ ] (Facoltativo) `axiom.mail.from` / `AXIOM_MAIL_FROM` e credenziali SMTP Zoho in `config/main-app` e `config/webflux`.
- [ ] `docker compose build backend webflux && docker compose up -d backend webflux`.
- [ ] Log: `Started MainAppApplication` / `Started WebfluxModuleApplication`, nessun errore Mongo
      (se Mongo puntasse a `localhost:27017` la mappatura dell'URI non è stata applicata).
- [ ] Prova: login dashboard con una sessione già aperta (token vecchio ancora valido), SSE della sala, caricamento
      di una foto prodotto, download dal file manager, pagina pagamenti (chiavi Stripe/SumUp lette), invio email
      (registrazione o modulo contatti).
- [ ] Rollback: rimettere le immagini precedenti. Token e chiavi cifrate scritti dalla nuova versione sono nel
      formato vecchio, quindi leggibili anche dalla versione precedente.

## Accedi con Account Axiom (SSO)

Nuovo, **spento di default** (nessun effetto finché il container non riceve `AXIOM_SSO_ENABLED=true` e le altre
`AXIOM_SSO_*`). Endpoint, regole di collegamento degli account, variabili per locale/staging/produzione e verifica in
[SSO.md](SSO.md). All'avvio Hibernate aggiunge `users.sso_subject` e la tabella `sso_session` (nessuna migrazione).
Il mapping `AXIOM_SSO_*` → `app.sso.*` sta in `LegacyPropertiesEnvironmentPostProcessor`.

## Librerie axiom-common

I servizi del progetto mantengono le stesse firme e delegano agli starter (nessun chiamante modificato).

| Servizio | Starter | Compatibilità |
|---|---|---|
| `JwtService` (main-app e webflux) | `AxiomJwtService` (auth) | stessa chiave `jwt.application.key`, HS256 forzato anche con chiavi da 64 byte, subject = username, claim `email`, `id` (+ `imp`, `impBy`, `impByEmail`), nessun claim `roles`/`role`/`tv` |
| `SecretCipher` | `AxiomFieldEncryptor` (security) | stesso AES-256-GCM, stessa chiave `app.secrets.encryption-key`, stesso layout iv‖testo‖tag: `SecretCipher` converte il prefisso `v1:` ↔ `axenc:v1:v1:`. A DB resta `v1:`. Chiave assente/segnaposto/non valida: l'app parte, 503 come prima |
| `EmailService` (common) | `AxiomEmailService` (mail) | stesse firme e template Thymeleaf, UTF-8, mittente configurabile |
| `ImageService`, `FileService`, `ImageController` | `AxiomBucketService` (storage) | stesso bucket, stesse chiavi degli oggetti, indirizzamento virtual-host come prima (URL firmati invariati); solo `Content-Type` sugli oggetti come prima. Le copie verso il bucket "eliminati" usano ancora l'`S3Client` diretto (stesso client dello starter) |

Restano del progetto: reCAPTCHA + `LoginAttemptTracker`, OTP telefono con Prelude, audit del superadmin,
ottimizzazione immagini in locale (nessun media-worker).

**Controllo automatico degli upload** (axiom-security-starter): **spento** (`axiom.security.upload.auto-filter-enabled=false`).
Rifiuterebbe con un 422 (in un formato diverso dalle nostre risposte) file che oggi vengono accettati: foto con
estensione che non corrisponde al contenuto (es. JPEG salvati come `.png`, frequente da WhatsApp/screenshot), nomi con
`..`, file `.html`/`.js` nel file manager. Per attivarlo: `axiom.security.upload.auto-filter-enabled=true`
(il limite di dimensione segue già `spring.servlet.multipart.max-file-size`). Restano attivi gli header HTTP
`Referrer-Policy` e `Permissions-Policy` dello starter (oltre a quelli già messi da Spring Security).

Rimossi: `GmailSender` (codice commentato con credenziali: **revocare la password per app Gmail** che compariva
nella storia git), `Utilities.encrypt()` (AES/ECB, mai usato), le versioni fissate a mano di gson, jackson,
`com.sun.mail:jakarta.mail`, `io.r2dbc:r2dbc-postgresql 0.8.9` (ora `org.postgresql:r2dbc-postgresql` gestito da Boot),
stripe-java e gson dal modulo common (non usati lì).

## JSON (Jackson 3)

- Mapper di Spring: `spring.jackson.use-jackson2-defaults=true` e `spring.jackson.mapper.detect-parameter-names=true`
  (default nel codice). In più `JacksonCompatibilityConfiguration` (common) ripristina la regola di Jackson 2 sui
  costruttori: se una classe ha il costruttore vuoto, un costruttore con argomenti non annotato **non** viene usato per
  leggere il JSON e non cambia l'ordine delle proprietà. Senza, Jackson 3 avrebbe letto `LoginUser`, `CategoryDto`,
  `ProductDto`... con il costruttore con argomenti e riordinato campi come quelli di `ComandHistoryEntry`.
- ObjectMapper "privati" (`new ObjectMapper()` in ~20 classi): ora `LegacyJson.newMapper()`, cioè
  `JsonMapper.builderWithJackson2Defaults()`. Dove si leggeva `JsonNode.asText()` su valori che possono essere null o
  oggetti si usa `LegacyJson.text()` (Jackson 3 restituirebbe "" invece di "null", o un'eccezione).
- `AuthResponse` esce con `"new": true/false` (getter `isNew()`), **non** `"isNew"`: è sempre stato così, i client non
  leggono quel campo. Lasciato invariato.
- Unica differenza nota: il testo degli errori di JSON malformato (posizione riportata da Jackson 3 in modo diverso).

## Test di compatibilità

| Test | Cosa verifica |
|---|---|
| `main-app/.../contract/JsonContractTest` | 7 gruppi di casi: JSON di `AuthResponse` (login, impersonazione, errore), `DataResponse`, date/numeri/`Optional`/`Duration`, regole sui costruttori, richieste accettate e rifiutate. Stringhe attese prodotte da Boot 3.4 **prima** della migrazione |
| `main-app/.../security/LegacyJwtCompatibilityTest` | token generati dal vecchio `JwtService` (normale, impersonazione, scaduto) con la vera autoconfigurazione di axiom-auth-starter; token nuovi: header `{"alg":"HS256"}`, claim esattamente `email,id,sub,iat,exp`, verificabili con jjwt e la stessa chiave (rollback) |
| `webflux-module/.../LegacyJwtCompatibilityTest` | webflux accetta i token vecchi di main-app |
| `main-app/.../crypto/SecretCipherTest` | un valore cifrato dalla versione precedente si decifra; i valori nuovi restano `v1:` e si decifrano con l'algoritmo vecchio; 503 senza chiave |
| `common/.../LegacyPropertiesEnvironmentPostProcessorTest` | `spring.data.mongodb.uri` da file e da `SPRING_DATA_MONGODB_URI` arriva a `spring.mongodb.uri`; i nomi nuovi impostati esplicitamente vincono; default JWT/Jackson/upload |

`CategoryControllerTest` e `IngredientControllerTest` avviano il contesto completo di main-app e usano Postgres, Mongo e
Kafka locali (configurazione in `main-app/src/main/resources/application.properties`, non versionato).
`WebfluxModuleApplicationTests` avvia il contesto di webflux con i listener Kafka spenti.

```bash
JAVA_HOME=".../jdk-25" ./mvnw clean verify
```

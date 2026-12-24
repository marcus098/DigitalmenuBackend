FROM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /app

# Credenziali per GitHub Packages (librerie com.axiomgroup:axiom-*): token con permesso read:packages.
#   docker build --build-arg GITHUB_TOKEN=ghp_... -f Dockerfile .
#   (docker compose: build.args GITHUB_TOKEN: ${GITHUB_TOKEN}, vedi docs/MIGRAZIONE_BOOT4.md)
# Il token resta solo nello stage di build, non nell'immagine finale.
ARG GITHUB_ACTOR=""
ARG GITHUB_TOKEN=""
RUN if [ -n "$GITHUB_TOKEN" ]; then \
      mkdir -p /root/.m2 && \
      printf '<settings><servers><server><id>github</id><username>%s</username><password>%s</password></server></servers></settings>\n' \
        "${GITHUB_ACTOR:-marcus098}" "$GITHUB_TOKEN" > /root/.m2/settings.xml; \
    fi

# Copy pom files first for dependency layer caching (tutti i moduli: il pom radice li elenca)
COPY pom.xml .
COPY common/pom.xml common/
COPY main-app/pom.xml main-app/
COPY webflux-module/pom.xml webflux-module/

# A GitHub Packages si chiedono solo le librerie com.axiomgroup (.mvn/rrf/groupId-github.txt). Senza questo filtro Maven
# cerca lì, e non trova, ognuna delle circa 1.800 dipendenze prima di passare a Maven Central: 10 minuti invece di 2.
COPY .mvn/rrf .mvn/rrf/
ENV MAVEN_ARGS="-Daether.remoteRepositoryFilter.groupId=true -Daether.remoteRepositoryFilter.groupId.basedir=/app/.mvn/rrf"
# Dipendenze di tutti i moduli in un livello a parte: si riscaricano solo se cambia un pom. Fino a qui i due Dockerfile
# (backend e webflux) devono restare identici: così Docker costruisce questo livello una volta sola per entrambi.
RUN mvn dependency:go-offline -B -q

# Copy sources
COPY common/src common/src/
COPY main-app/src main-app/src/

RUN mvn clean package -DskipTests -B -q -pl main-app -am

# Runtime su Ubuntu (glibc), non Alpine: la libreria webp-imageio carica un libwebp nativo compilato per glibc.
# Su Alpine (musl) la conversione in WebP falliva e la lettura di un .webp mandava in crash la JVM.
FROM eclipse-temurin:25-jre
WORKDIR /app
# wget/curl c'erano nell'immagine Temurin 17 e servono alle diagnostiche di docs/SERVER_DEPLOY.md (Ollama, Expo)
RUN apt-get update && apt-get install -y --no-install-recommends wget curl && rm -rf /var/lib/apt/lists/*
# Utente non-root
RUN groupadd --system app && useradd --system --gid app --no-create-home --shell /usr/sbin/nologin app
COPY --from=builder /app/main-app/target/main-app-*.jar app.jar
USER app:app
# Nessun application.properties nell'immagine (vedi .dockerignore): la configurazione arriva a runtime
# via variabili d'ambiente (relaxed binding Spring), es. SPRING_DATASOURCE_URL, SPRING_DATASOURCE_PASSWORD,
# SPRING_DATA_MONGODB_URI (ancora accettata: riportata su spring.mongodb.uri di Boot 4), SPRING_KAFKA_BOOTSTRAP_SERVERS,
# oppure montando un file e usando SPRING_CONFIG_ADDITIONAL_LOCATION=/config/ (es. -v ./config:/config:ro).
# Fuso orario del business: le date/ore senza offset (comande, pagamenti, pausa asporto) sono ore italiane.
# La JVM usa il proprio database dei fusi (non serve tzdata); anche il main() imposta Europe/Rome.
ENV TZ=Europe/Rome
EXPOSE 8085
# --enable-native-access: webp-imageio carica libwebp via JNI (da Java 24 senza il flag la JVM stampa un avviso).
ENTRYPOINT ["java", \
  "-XX:+UseContainerSupport", \
  "-XX:MaxRAMPercentage=75.0", \
  "-Duser.timezone=Europe/Rome", \
  "--enable-native-access=ALL-UNNAMED", \
  "-jar", "app.jar"]

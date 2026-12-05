# syntax=docker/dockerfile:1.7
#
# Builds the Kill Bill server (profiles/killbill) from this repository.
#
# Targets:
#   killbill  (default) Tomcat 11 + the Kill Bill WAR built from source
#   db        MariaDB with the Kill Bill and Kaui schemas preloaded (dev/test only)
#
# Build from the repository root:
#   docker build -f docker/Dockerfile -t killbill .
#   docker build -f docker/Dockerfile --target db -t killbill-db .
#
# Maven credentials (optional): Kill Bill publishes recent dependencies only to
# its authenticated Cloudsmith repositories. Pass a Maven settings.xml as a
# BuildKit secret to use them:
#   docker build -f docker/Dockerfile --secret id=maven_settings,src=settings.xml .

ARG JDK_IMAGE=eclipse-temurin:21-jdk-noble
ARG TOMCAT_IMAGE=tomcat:11.0-jre21-temurin-noble
ARG MARIADB_IMAGE=mariadb:10.11

############################################################################
# Build stage: compile profiles/killbill and the modules it depends on
############################################################################
FROM ${JDK_IMAGE} AS build

# Same Maven version as the repository's CI (.github/workflows/ci.yml)
ARG MAVEN_VERSION=3.10.0
RUN set -eux; \
    base="https://archive.apache.org/dist/maven/maven-3/${MAVEN_VERSION}/binaries"; \
    curl -fsSLo /tmp/maven.tgz "${base}/apache-maven-${MAVEN_VERSION}-bin.tar.gz"; \
    echo "$(curl -fsSL "${base}/apache-maven-${MAVEN_VERSION}-bin.tar.gz.sha512" | cut -d' ' -f1)  /tmp/maven.tgz" | sha512sum -c -; \
    mkdir -p /opt/maven; \
    tar -xzf /tmp/maven.tgz -C /opt/maven --strip-components=1; \
    rm /tmp/maven.tgz; \
    ln -s /opt/maven/bin/mvn /usr/local/bin/mvn

WORKDIR /src
COPY . .

# Skip tests and the static checks, as the repository's CI does for its build step.
# The maven_settings secret is optional: without it, Maven uses its defaults.
RUN --mount=type=cache,target=/root/.m2/repository \
    --mount=type=secret,id=maven_settings,required=false \
    set -eux; \
    settings=""; \
    if [ -s /run/secrets/maven_settings ]; then settings="-s /run/secrets/maven_settings"; fi; \
    mvn ${settings} --batch-mode --errors --no-transfer-progress \
        -Dmaven.repository.credentialScope=id \
        -DskipTests=true \
        -Dcheck.skip-dependency=true \
        -Dcheck.skip-dependency-scope=true \
        -Dcheck.skip-dependency-versions=true \
        -Dcheck.skip-duplicate-finder=true \
        -Dcheck.skip-enforcer=true \
        -Dcheck.skip-rat=true \
        -Dcheck.skip-spotbugs=true \
        -pl profiles/killbill -am \
        package; \
    war="$(find profiles/killbill/target -maxdepth 1 -name 'killbill-profiles-killbill-*.war' | sort | head -n1)"; \
    test -n "${war}"; \
    mkdir -p /out/ROOT; \
    cd /out/ROOT && jar -xf "/src/${war}"

# Schema for the db target, generated the same way the repository's CI does
RUN set -eux; \
    mkdir -p /out/schema; \
    bash bin/db-helper -a dump --driver mysql -f /tmp/killbill-ddl.sql; \
    { echo 'USE killbill;'; cat /tmp/killbill-ddl.sql; } > /out/schema/10-killbill.sql

############################################################################
# db target: MariaDB with both schemas preloaded (development and CI only)
############################################################################
FROM ${MARIADB_IMAGE} AS db

ARG KAUI_DDL_REF=master
COPY docker/db/00-databases.sql /docker-entrypoint-initdb.d/00-databases.sql
COPY --from=build /out/schema/10-killbill.sql /docker-entrypoint-initdb.d/10-killbill.sql
ADD https://raw.githubusercontent.com/killbill/killbill-admin-ui/${KAUI_DDL_REF}/db/ddl.sql /tmp/kaui-ddl.sql
RUN { echo 'USE kaui;'; cat /tmp/kaui-ddl.sql; } > /docker-entrypoint-initdb.d/20-kaui.sql \
    && rm /tmp/kaui-ddl.sql

############################################################################
# killbill target (default): Tomcat 11 running the Kill Bill WAR
############################################################################
FROM ${TOMCAT_IMAGE} AS killbill

LABEL org.opencontainers.image.title="killbill" \
      org.opencontainers.image.description="Kill Bill subscription billing and payments server, built from source" \
      org.opencontainers.image.licenses="Apache-2.0"

ENV KILLBILL_HOME=/var/lib/killbill \
    TZ=UTC

# Kill Bill reads killbill.properties from KILLBILL_HOME. Any property can also be
# set with an environment variable: KB_ + the property name with dots replaced by
# underscores, e.g. KB_org_killbill_dao_url for org.killbill.dao.url.
ENV CATALINA_OPTS="-Dorg.killbill.server.properties=file:///var/lib/killbill/killbill.properties \
    -Dorg.killbill.osgi.bundle.install.dir=/var/lib/killbill/bundles \
    -Djava.security.egd=file:/dev/./urandom \
    -Duser.timezone=UTC \
    -Dfile.encoding=UTF-8 \
    -XX:+ExitOnOutOfMemoryError"

RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends curl; \
    rm -rf /var/lib/apt/lists/*; \
    rm -rf "${CATALINA_HOME}/webapps" "${CATALINA_HOME}/webapps.dist"; \
    mkdir -p "${CATALINA_HOME}/webapps" "${KILLBILL_HOME}/bundles"; \
    useradd --system --uid 10001 --home-dir "${KILLBILL_HOME}" --shell /usr/sbin/nologin killbill

COPY --from=build /out/ROOT ${CATALINA_HOME}/webapps/ROOT
COPY docker/killbill.properties ${KILLBILL_HOME}/killbill.properties

RUN chown -R killbill:killbill "${CATALINA_HOME}" "${KILLBILL_HOME}"

USER killbill
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=10s --start-period=180s --retries=3 \
    CMD curl -fsS http://localhost:8080/1.0/healthcheck > /dev/null || exit 1

CMD ["catalina.sh", "run"]

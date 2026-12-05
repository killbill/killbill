# Kill Bill Docker image

The `docker-image` GitHub Actions workflow (`.github/workflows/docker-image.yml`) builds the
Kill Bill server (`profiles/killbill`) from this repository and pushes it to GitHub Container
Registry.

| Image | Contents |
|---|---|
| `ghcr.io/<owner>/killbill` | Tomcat 11 on Java 21 running the Kill Bill WAR |
| `ghcr.io/<owner>/killbill-db` | MariaDB 10.11 with the Kill Bill and Kaui schemas preloaded. For development and CI only. |

## When the workflow runs

| Event | Result |
|---|---|
| Push to `master` | Builds, tests, and pushes `:master` and `:sha-<short>` |
| Tag `killbill-X.Y.Z` | Builds, tests, and pushes `:X.Y.Z` and `:latest` |
| Pull request | Builds and tests only. Nothing is pushed. |
| Manual run (Actions tab) | Same as a push for the selected branch |

Each run starts the image against the `killbill-db` image and waits for
`/1.0/healthcheck` to answer before pushing anything.

## Maven dependencies

Recent Kill Bill dependencies, including the parent POM `killbill-oss-parent`, are published
only to Kill Bill's authenticated Cloudsmith repositories, not to Maven Central. To build such a
version, add these repository secrets (Settings > Secrets and variables > Actions):

- `CLOUDSMITH_CENTRAL_PASSWORD`
- `CLOUDSMITH_KILLBILL_MAVEN_REPO_PASSWORD`

Without them, the workflow uses Maven Central only, which works for versions whose
dependencies are all published there.

## Configuration

The image reads `/var/lib/killbill/killbill.properties`; the default is
`docker/killbill.properties`. Override settings in either of two ways:

- Mount your own file: `-v /path/killbill.properties:/var/lib/killbill/killbill.properties`
- Set environment variables: `KB_` plus the property name with dots replaced by underscores,
  for example `KB_org_killbill_dao_url=jdbc:mysql://mydb:3306/killbill`

Plugins are loaded from `/var/lib/killbill/bundles`. Mount a volume there to keep them.

## Running locally

```
KILLBILL_IMAGE=ghcr.io/<owner>/killbill:master \
KILLBILL_DB_IMAGE=ghcr.io/<owner>/killbill-db:master \
docker compose -f docker/docker-compose.yml up
```

- Kill Bill API: http://localhost:8080 (API explorer at `/api.html`)
- Kaui: http://localhost:9090

New packages on ghcr.io are private. Run `docker login ghcr.io` first, or make the package
public from its settings page.

## Before using in production

- Use a managed database instead of `killbill-db`, and set your own credentials.
- Run at least two instances behind a load balancer and a reverse proxy.
- Keep servers and the database on UTC.
- Encrypt sensitive properties with Jasypt.
- See https://docs.killbill.io/latest/userguide_deployment.html.

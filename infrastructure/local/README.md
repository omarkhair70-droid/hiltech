# HILTECH local platform

Status: **BOOTSTRAP local/dev runtime**

This directory runs the frozen external service contracts locally without pretending to be production infrastructure.

Services:
- PostgreSQL 18.6,
- Keycloak 26.7.4,
- OpenFGA 1.20.0,
- OpenFGA CLI 0.7.20 helper,
- Moto 5.2.3 S3-compatible disposable object-storage endpoint.

The HILTECH Spring server and native apps remain normal repository builds; this Compose file supplies their local external dependencies.

## Daily native development on Windows

Start Docker Desktop and use JDK 21 and Python 3.11 or newer. Build the server
once for the current source, then start the local design lab from the repository root.

```powershell
.\gradlew.bat :server:application:bootJar
py -3 infrastructure/local/daily.py --jar server/application/build/libs/application-0.1.0-SNAPSHOT.jar
```

The lab uses the `hiltech-daily` Compose project and keeps PostgreSQL, Keycloak
and OpenFGA data across restarts. The API listens on `127.0.0.1:8080`, and both
clients use `http://127.0.0.1:8081/realms/hiltech` for browser sign-in. The script
prints the path to the generated local credentials for `design-admin` and
`design-viewer`. Both are synthetic. The administrator can activate People
administration through the existing Company administration workspace. The viewer
has company membership and can exercise the limited-access experience. Existing
local governance and passwords are left intact on subsequent starts.

Set the same endpoints when building the Windows application and the Android
debug APK. Use `:apps:desktopApp:packageMsi` when WiX is installed on the Windows
build host. The portable application image starts directly from its launcher.

```powershell
.\gradlew.bat :apps:desktopApp:createDistributable :apps:androidApp:assembleDebug `
  '-Philtech.apiBaseUrl=http://127.0.0.1:8080' `
  '-Philtech.oidcIssuerUri=http://127.0.0.1:8081/realms/hiltech'
adb devices
adb -s <emulator-serial> reverse tcp:8080 tcp:8080
adb -s <emulator-serial> reverse tcp:8081 tcp:8081
adb -s <emulator-serial> install -r apps/androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

The Windows launcher is under `apps/desktopApp/build/compose/binaries/main/app`.
The two forwarded ports allow the Android emulator and its sign-in browser to
reach the same Windows loopback services. The debug Android client allows HTTP
to the loopback address only. Keep public clients on the release signing and
HTTPS path.

Reuse the lab and run targeted tests or the affected app build during design
work. Run both native package checks and the integration suite when advancing
the shared candidate. Rebuild the server only when server code or its dependencies
change. Run `daily.py` with `--restart-api` to apply the rebuilt server or new
migrations while retaining the lab volume. The restart targets only the API
process started by this script.

## Start

From repository root:

```bash
docker compose --env-file infrastructure/local/.env.example \
  -f infrastructure/local/docker-compose.yml up -d postgres keycloak openfga-migrate openfga moto
```

For personal local values, copy `.env.example` outside source control or to an ignored local file and change the development-only passwords.

## PostgreSQL ownership

One local PostgreSQL server hosts three isolated databases/users:

- `hiltech` owned by `hiltech_app`,
- `hiltech_keycloak` owned by `hiltech_keycloak`,
- `hiltech_openfga` owned by `hiltech_openfga`.

The separate owners intentionally mirror the production isolation contract. Keycloak/OpenFGA credentials do not grant access to HILTECH business tables.

Application JDBC default for this stack:

```text
jdbc:postgresql://127.0.0.1:5432/hiltech
user=hiltech_app
password=hiltech-app-local
```

Run Flyway through the normal server build; do not let a local service invent an alternate migration path.

## Keycloak

Local issuer:

```text
http://127.0.0.1:8081/realms/hiltech
```

The imported safe realm configuration creates the frozen public native client:

```text
client_id=hiltech-native
Authorization Code=true
PKCE=S256
Direct Access Grant=false
Android redirect=com.hiltech.app:/oauth2redirect
Windows loopback=http://127.0.0.1:*
```

No application user/password fixture is committed.

Useful local server configuration:

```text
HILTECH_OIDC_ENABLED=true
HILTECH_OIDC_ISSUER_URI=http://127.0.0.1:8081/realms/hiltech
```

Keycloak `start-dev` is **local-only**. Production uses the frozen OCI/private-network/TLS contract.

## OpenFGA

Local API:

```text
http://127.0.0.1:8082
```

Playground:

```text
http://127.0.0.1:3000
```

The database migration runs before the OpenFGA service.

Import the canonical frozen model + fixtures with the pinned CLI:

```bash
docker compose --env-file infrastructure/local/.env.example \
  -f infrastructure/local/docker-compose.yml \
  --profile tools run --rm openfga-cli \
  store import --file /contracts/first-slice-model.fga.yaml
```

The command prints the created store/model identifiers. Put those runtime values into:

```text
HILTECH_FGA_ENABLED=true
HILTECH_FGA_API_URL=http://127.0.0.1:8082
HILTECH_FGA_STORE_ID=<created store id>
HILTECH_FGA_MODEL_ID=<created authorization model id>
```

Do not create a second hand-maintained local authorization model.

## Object storage

Moto local endpoint:

```text
http://127.0.0.1:5000
```

It is disposable protocol infrastructure, not the production provider.

The production evidence adapter stays S3-compatible and production uses OCI Object Storage + KMS. For local contract verification, the Bootstrap evidence-storage CI/test creates the private bucket and proves:
- signed single PUT,
- expected SHA-256,
- retry after corrupt/truncated upload,
- authoritative finalization re-hash,
- private unsigned read denial,
- signed GET.

## Reset

To discard all local service state:

```bash
docker compose --env-file infrastructure/local/.env.example \
  -f infrastructure/local/docker-compose.yml down -v
```

Resetting local state is not a migration strategy and has no production equivalent.

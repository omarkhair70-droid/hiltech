# HILTECH remote development on Oracle/Coolify

This Compose project hosts synthetic development data on an existing Oracle host
with the Coolify Traefik proxy. It uses an independent PostgreSQL volume,
separate database owners, a dedicated Keycloak realm and an authenticated
OpenFGA store. Use only development DNS names and verified HTTPS. Keep the
company approval package, real records and private operator evidence outside
this repository.

## Start and verify

1. Check host capacity and confirm the dev hostnames are assigned to the existing
   proxy. The project caps CPU and memory, shares only the Coolify ingress
   network with other projects and keeps PostgreSQL and OpenFGA on its own
   internal network. The Keycloak administration endpoint is bound to server
   loopback. Access it with authorized SSH.
2. Run `python3 infrastructure/coolify/development/bootstrap.py "$state"
   initialize --api-host "$api_host" --auth-host "$auth_host"`. Use an
   owner-only directory for `state` and protect its Compose environment file.
3. Run `sudo docker compose --env-file "$state/compose.env" -f
   infrastructure/coolify/development/compose.yaml up -d postgres keycloak
   openfga`. Once Keycloak is ready, run the bootstrap script with
   `"$state" configure-providers`. This installs the reviewed OpenFGA model
   and checks contextual allow and deny. It also assigns user-management
   authority to the development provisioning client.
4. Use the verified Boot JAR and matching migration tree with
   [Dockerfile.server](../Dockerfile.server). Build the image locally on Oracle
   from this prebuilt JAR and the migrations, label the source revision and
   tag it `hiltech-development-api:<source-sha>`. Record the actual JAR SHA-256,
   image ID and source tree. Set `HILTECH_DEV_SOURCE_SHA` to that tag's commit
   in the private environment file, then run the same Compose command using
   `--profile api up -d hiltech-api`.
5. Verify the API's HTTPS readiness, the exact native OIDC issuer and public
   discovery, denial for anonymous API requests, private Keycloak administration
   and successful Flyway history. Configure the initial synthetic organization
   and first administrator using the existing daily seed pattern and
   `provision-responsibility-administrator` entry point. Provision the remaining
   accounts through People with temporary credential handoff and assign only
   their enumerated responsibilities through the owning commands. Keep
   sensitive personnel reads and payment preparation, review and posting
   independently scoped.

After a trusted organization seed or an upgrade from an older deployment,
reconcile missing membership projections with
`reconcile-organization-memberships <organization-id>`. Run it in the API
container environment with Traefik disabled for the one-off command. It queues
only missing projections sourced from current memberships in that organization.

For an approved expansion of the existing pilot administrator's commercial
or procurement grant ceiling, use `extend-development-responsibility-ceiling`
with the same arguments as initial administrator provisioning. The command
requires the development database and pilot organization. Pass the existing
pilot administrator as operator and administrator, an explicit approval
reference, and `false` for onward delegation. It audits additions and preserves
existing assignments. Assign operational responsibilities through People, then
set the independent `COMMERCIAL_QUOTE` reviewer through company review
workflows. Releasing a quote requires approval of that exact version.

Google connection status is available in Sales & Tenders to a user with
`SALES_RELEASE`. Use a dedicated development OAuth client that registers the
development API's HTTPS `/v1/commercial/oauth/callback` URL. Store the client
ID, client secret and mail encryption key in the private Compose environment.
The provider remains unavailable until the required values are configured.

## Native packages

Use the same HTTPS API and OIDC issuer for both builds. On Windows with JDK 21,
Android SDK and WiX installed, run:

```powershell
.\gradlew.bat :apps:desktopApp:packageMsi :apps:androidApp:assembleDebug `
  '-Philtech.developmentPackage=true' `
  "-Philtech.apiBaseUrl=$apiBaseUrl" `
  "-Philtech.oidcIssuerUri=$oidcIssuer"
```

Development uses its own Windows package and Android debug application ID.
The development Android redirect is
`com.hiltech.app.development:/oauth2redirect`. Windows uses its existing
loopback callback. Publish engineering packages privately and record runtime
installation and authentication evidence per device.

## Database recovery

Run `bash infrastructure/coolify/development/backup.sh "$state"` on Oracle.
It encrypts three custom-format PostgreSQL dumps, verifies decryption, and
restores each into a separate temporary database in the development PostgreSQL
instance. It checks migrated application, realm and authorization model rows.
Keep the encryption passphrase under separate private access and transport the
encrypted backup over approved SSH to the off-host repository. Rehearse once
again if the backup format or provider changes. Evidence object storage is
disabled in the development starter and outside this database backup.

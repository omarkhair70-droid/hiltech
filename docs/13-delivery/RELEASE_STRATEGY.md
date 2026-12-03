# HILTECH Release Strategy

Status: PRE-CODE DELIVERY SPEC v0.1

## Principle

HILTECH is an internal operating system first.

Release strategy prioritizes:
- controlled internal rollout,
- fast learning,
- no data loss,
- backward compatibility,
- supportability.

---

# Environments

## Local
Developer machine.

## CI/Test
Automated ephemeral/integration.

## Staging
Production-like test environment.

## Production
Real HILTECH data/work.

No production data casually copied to lower environments.

---

# Server Release

Preferred:
- immutable build artifact/container.
- migrations reviewed and rehearsed.
- deploy with health checks.
- backward-compatible transition where client versions overlap.
- observe before full rollout.

---

# Android

Stages:
1. internal engineering.
2. controlled HILTECH employee testers.
3. broader internal workforce.
4. production distribution.

Google Play/internal distribution decision finalized later.

Staged rollout where supported.

---

# Windows

Stages:
1. test machines.
2. Ahmed/office pilot.
3. selected PM/warehouse.
4. broader office rollout.

Need:
- signed installer.
- update mechanism.
- rollback/previous installer availability.
- local DB preservation.

## Build and verify signed native packages

On an authorized signing machine, use a clean checkout and the reviewed full
Git SHA in `HILTECH_PROD_APPROVED_COMMIT`. Set `HILTECH_PROD_API_URL`,
`HILTECH_PROD_OIDC_ISSUER` and `HILTECH_PROD_OIDC_CLIENT_ID` to the approved
release identity configuration. Keep these values consistent across packages.

- Android requires the installed SDK Build Tools (`apksigner` on `PATH`), the
  existing `HILTECH_ANDROID_KEYSTORE` outside the checkout, `HILTECH_ANDROID_KEY_ALIAS`,
  and the expected `HILTECH_ANDROID_SIGNING_CERT_SHA256`. Inject
  `HILTECH_ANDROID_KEYSTORE_PASSWORD` and `HILTECH_ANDROID_KEY_PASSWORD` through
  the authorized secure environment. Use an Android version code above the
  last distributed build.
- Windows requires WiX, Windows SDK SignTool and the authorized KeyLocker
  client configured locally. Use `HILTECH_WINDOWS_KEYPAIR_ALIAS` and
  `HILTECH_WINDOWS_SIGNING_CERT_SHA256` for the approved HILTECH certificate.
  Signature verification checks Windows trust, the timestamp and the pinned
  certificate fingerprint.

Run Python 3.11 or later. Substitute the approved versions and use two new
output directories outside the checkout.

```text
python -B scripts/devops/package_native_release.py android --version <version> --android-version-code <code> --output <android-output>
python -B scripts/devops/package_native_release.py windows --version <version> --output <windows-output>
```

Each package is delivered with its Git SHA, version, size, checksum and signer
fingerprint. Retain the existing rollback artifacts. Install and exercise the
same signed bytes on the target devices with approved role fixtures, then
record both acceptance results against the production-readiness gate before
distributing them through the internal release path.

---

# Rollout by Company Function

Do not turn on every module company-wide on day one.

Suggested operational adoption:

1. Identity/People.
2. Projects/Work.
3. Warehouse/Assets.
4. Field execution.
5. Procurement.
6. Finance/Imprest.
7. Payroll.
8. Sales.
9. Maintenance/Security.
10. external portals later.

The full architecture exists before this; rollout is operational adoption sequencing.

---

# Feature Flags

Use only where valuable:
- controlled pilot.
- risky integration.
- staged role enablement.

Do not use feature flags to hide permanently unfinished architecture.

---

# Backward Compatibility

Server must account for temporarily older Android/Windows clients.

For breaking contract:
- add compatible path first,
- release clients,
- observe adoption,
- remove old path later.

---

# Release Health

Watch:
- crashes.
- sync backlog.
- API errors.
- DB latency.
- event failures.
- auth failures.
- integration health.
- business error spikes.

---

# Stop / Rollback Criteria

Examples:
- data corruption risk.
- permission leak.
- duplicated financial/custody actions.
- migration failure.
- widespread sync loss.
- authentication outage.

UI cosmetic bug alone normally does not justify database rollback.

---

# Release Notes

Internal release note:
- user-visible changes.
- workflow changes.
- known limitations.
- migration/operational notes.
- support path.

---

# Client Portal

External client-facing release is intentionally last after internal system stability.

#!/usr/bin/env python3
"""Build and verify one HILTECH native package on an authorized signing machine."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory


ROOT = Path(__file__).resolve().parents[2]
PUBLIC_SETTINGS = {
    "hiltech.apiBaseUrl": "HILTECH_PROD_API_URL",
    "hiltech.oidcIssuerUri": "HILTECH_PROD_OIDC_ISSUER",
    "hiltech.oidcClientId": "HILTECH_PROD_OIDC_CLIENT_ID",
}


def required(name):
    value = os.environ.get(name, "").strip()
    if not value:
        raise ValueError(f"Required release setting is missing: {name}")
    return value


def run(*args, capture=False, env=None):
    return subprocess.run(args, cwd=ROOT, env=env, check=True, text=True, capture_output=capture).stdout


def executable(name):
    path = shutil.which(name)
    if path is None:
        raise ValueError(f"Release tool is unavailable: {name}")
    return path


def source_commit():
    approved = required("HILTECH_PROD_APPROVED_COMMIT")
    if not re.fullmatch(r"[0-9a-f]{40}", approved):
        raise ValueError("HILTECH_PROD_APPROVED_COMMIT must be a full Git SHA")
    head = run("git", "rev-parse", "HEAD", capture=True).strip()
    if head != approved or run("git", "status", "--porcelain", capture=True).strip():
        raise ValueError("Release signing requires a clean checkout at the approved Git commit")
    return head


def build_properties(version, android_code):
    from hiltech_production_gate import public_https_host

    parts = version.split(".")
    if (len(parts) != 3 or any(not re.fullmatch(r"0|[1-9][0-9]{0,4}", item) for item in parts)
            or any(int(item) > limit for item, limit in zip(parts, (255, 255, 65535)))):
        raise ValueError("Release version must be major.minor.patch within Windows Installer limits")
    settings = {key: required(env) for key, env in PUBLIC_SETTINGS.items()}
    for key in ("hiltech.apiBaseUrl", "hiltech.oidcIssuerUri"):
        try:
            public_https_host(settings[key])
            if not re.fullmatch(r"https://[A-Za-z0-9._:/-]+", settings[key]):
                raise ValueError("use an HTTPS URL with plain DNS and path characters")
        except ValueError as exc:
            raise ValueError(f"{PUBLIC_SETTINGS[key]}: {exc}") from exc
    if not re.fullmatch(r"[A-Za-z0-9._-]+", settings["hiltech.oidcClientId"]):
        raise ValueError("HILTECH_PROD_OIDC_CLIENT_ID is invalid")
    settings["hiltech.releaseVersion"] = version
    if android_code is not None:
        if not 1 <= android_code <= 2_100_000_000:
            raise ValueError("Android version code must be between 1 and 2100000000")
        settings["hiltech.releaseVersionCode"] = str(android_code)
    return [f"-P{key}={value}" for key, value in settings.items()]


def package_gradle(task, properties):
    wrapper = str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    build_env = {key: value for key, value in os.environ.items()
                 if not key.upper().startswith(("SM_", "HILTECH_ANDROID_KEY", "HILTECH_WINDOWS_KEYPAIR_"))}
    run(wrapper, task, "--no-daemon", "--console=plain", *properties, env=build_env)


def signer_digest(name):
    digest = required(name).lower().replace(":", "")
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError(f"{name} must contain the SHA-256 fingerprint of the approved certificate")
    return digest


def require_signer(observed, expected):
    if observed != [expected]:
        raise ValueError("The package signer does not match the approved signing certificate")


def package_android(target, properties):
    expected = signer_digest("HILTECH_ANDROID_SIGNING_CERT_SHA256")
    apksigner = executable("apksigner")
    keystore = Path(required("HILTECH_ANDROID_KEYSTORE")).resolve()
    if not keystore.is_file() or keystore.is_relative_to(ROOT):
        raise ValueError("Use the approved Android keystore from outside the source checkout")
    alias = required("HILTECH_ANDROID_KEY_ALIAS")
    required("HILTECH_ANDROID_KEYSTORE_PASSWORD")
    required("HILTECH_ANDROID_KEY_PASSWORD")
    package_gradle(":apps:androidApp:assembleRelease", properties)
    unsigned = ROOT / "apps/androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk"
    run(apksigner, "sign", "--ks", str(keystore), "--ks-key-alias", alias,
        "--ks-pass", "env:HILTECH_ANDROID_KEYSTORE_PASSWORD", "--key-pass", "env:HILTECH_ANDROID_KEY_PASSWORD",
        "--out", str(target), str(unsigned))
    verification = run(apksigner, "verify", "--print-certs", str(target), capture=True)
    require_signer(re.findall(r"^signer #\d+ certificate sha-256 digest: ([0-9a-f]{64})\s*$",
                              verification.lower(), re.MULTILINE), expected)
    return expected


def package_windows(target, properties, version):
    expected = signer_digest("HILTECH_WINDOWS_SIGNING_CERT_SHA256")
    smctl, signtool, powershell = map(executable, ("smctl", "signtool", "powershell"))
    alias = required("HILTECH_WINDOWS_KEYPAIR_ALIAS")
    package_gradle(":apps:desktopApp:packageMsi", properties)
    installer = ROOT / "apps/desktopApp/build/compose/binaries/main/msi" / f"HILTECH-{version}.msi"
    shutil.copyfile(installer, target)
    run(smctl, "sign", "--keypair-alias", alias, "--input", str(target))
    run(signtool, "verify", "/pa", "/tw", str(target))
    check_certificate = """
        $ErrorActionPreference = 'Stop'
        $signature = Get-AuthenticodeSignature -LiteralPath $env:HILTECH_RELEASE_MSI_PATH
        if ($signature.Status -ne 'Valid' -or !$signature.TimeStamperCertificate) { exit 1 }
        $sha256 = [Security.Cryptography.SHA256]::Create()
        [BitConverter]::ToString($sha256.ComputeHash($signature.SignerCertificate.RawData)).Replace('-', '')
    """
    fingerprint = run(powershell, "-NoProfile", "-NonInteractive", "-Command", check_certificate,
                      capture=True, env={**os.environ, "HILTECH_RELEASE_MSI_PATH": str(target)})
    require_signer([fingerprint.strip().lower()], expected)
    return expected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=("android", "windows"))
    parser.add_argument("--version", required=True)
    parser.add_argument("--android-version-code", type=int)
    parser.add_argument("--output", type=Path, required=True, help="New directory for the verified release package")
    args = parser.parse_args()
    try:
        android = args.platform == "android"
        if android != (args.android_version_code is not None):
            raise ValueError("Pass --android-version-code only for Android releases")
        if not android and os.name != "nt":
            raise ValueError("Windows packaging and signing require an authorized Windows machine")
        destination = args.output.resolve()
        if destination.exists() or destination.is_relative_to(ROOT):
            raise ValueError("Provide a new output directory outside the source checkout")
        commit = source_commit()
        properties = build_properties(args.version, args.android_version_code)
        extension = "apk" if android else "msi"
        with TemporaryDirectory() as staging:
            file = Path(staging) / f"HILTECH-{args.version}-{commit[:12]}.{extension}"
            signer = package_android(file, properties) if android else package_windows(file, properties, args.version)
            if source_commit() != commit:
                raise ValueError("The checkout changed during the release build")
            with file.open("rb") as body:
                digest = hashlib.file_digest(body, "sha256").hexdigest()
            manifest = {
                "platform": args.platform, "version": args.version, "commit": commit,
                "filename": file.name, "sha256": digest, "sizeBytes": file.stat().st_size,
                "signingCertificateSha256": signer,
            }
            if android:
                manifest["androidVersionCode"] = args.android_version_code
            destination.mkdir()
            shutil.copyfile(file, destination / file.name)
            (destination / "release-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        if isinstance(exc, subprocess.CalledProcessError):
            print(f"Release tool failed with status {exc.returncode}", file=sys.stderr)
        else:
            print(str(exc), file=sys.stderr)
        return 1
    print(f"Verified signed {args.platform} package and checksum manifest at {destination}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

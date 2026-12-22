#!/usr/bin/env python3
"""Prepare private state for the isolated HILTECH development environment."""

import argparse
import json
import os
import re
import secrets
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "infrastructure" / "local"))
from daily import request, write_new
sys.path.insert(0, str(ROOT / "scripts" / "devops"))
from bootstrap_hiltech_openfga import (
    checked_id, contextual_check, ensure_model, pages, validated_model,
)

REALM = "hiltech-dev"
IDENTITY = "http://127.0.0.1:18081"
FGA_STORE = "hiltech-development"
SECRET_KEYS = (
    "HILTECH_PG_ADMIN_PASSWORD",
    "HILTECH_APP_DB_PASSWORD",
    "HILTECH_KEYCLOAK_DB_PASSWORD",
    "HILTECH_OPENFGA_DB_PASSWORD",
    "HILTECH_KC_BOOTSTRAP_ADMIN_PASSWORD",
    "HILTECH_KEYCLOAK_ADMIN_CLIENT_SECRET",
    "HILTECH_FGA_PRESHARED_KEY",
    "HILTECH_ACTIVITY_CURSOR_SIGNING_KEY",
    "HILTECH_APPROVAL_CURSOR_SIGNING_KEY",
    "HILTECH_INBOX_CURSOR_SIGNING_KEY",
)


def read_env(path):
    if path.stat().st_mode & 0o077:
        raise RuntimeError("Restrict the development Compose environment to its owner.")
    return dict(line.split("=", 1) for line in path.read_text().splitlines())


def write_env(path, values):
    contents = "".join(f"{key}={value}\n" for key, value in values.items())
    if path.exists():
        candidate = path.with_suffix(".new")
        write_new(candidate, contents)
        candidate.replace(path)
    else:
        write_new(path, contents)


def initialize(state, api_host, auth_host):
    if (api_host == auth_host or any(
        not re.fullmatch(r"hiltech-dev-[a-z0-9-]+(?:\.[a-z0-9-]+)+", host)
        for host in (api_host, auth_host)
    )):
        raise ValueError("Use two distinct development-only DNS names prefixed hiltech-dev-.")
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    if state.stat().st_mode & 0o077:
        raise RuntimeError("Restrict the development state directory to its owner.")
    realm_path = state / "hiltech-dev-realm.json"
    env_path = state / "compose.env"
    settings = {
        "HILTECH_DEV_API_HOST": api_host,
        "HILTECH_DEV_AUTH_HOST": auth_host,
        "HILTECH_DEV_REALM_FILE": str(realm_path.resolve()),
        "HILTECH_KC_BOOTSTRAP_ADMIN_USERNAME": "hiltech-dev-bootstrap",
    }
    if env_path.exists():
        values = read_env(env_path)
        if any(values.get(key) != value for key, value in settings.items()):
            raise RuntimeError("The existing development environment has different settings.")
    else:
        values = settings | {key: secrets.token_hex(32) for key in SECRET_KEYS}
        values["HILTECH_OPENFGA_DATABASE_URI"] = (
            "postgres://hiltech_openfga:" + values["HILTECH_OPENFGA_DB_PASSWORD"]
            + "@hiltech-development-db:5432/hiltech_openfga?sslmode=disable"
        )
        write_env(env_path, values)
    if not realm_path.exists():
        realm = json.loads((ROOT / "infrastructure/local/keycloak/hiltech-realm.json").read_text())
        realm.update(
            realm=REALM, displayName="HILTECH Development", sslRequired="external",
            loginWithEmailAllowed=False, resetPasswordAllowed=False, bruteForceProtected=True,
        )
        native = realm["clients"][0]
        native["name"] = "HILTECH Development Native"
        native["redirectUris"].append("com.hiltech.app.development:/oauth2redirect")
        native["protocolMappers"] = [{
            "name": "HILTECH native audience",
            "protocol": "openid-connect",
            "protocolMapper": "oidc-audience-mapper",
            "config": {
                "included.client.audience": "hiltech-native",
                "access.token.claim": "true",
                "id.token.claim": "false",
            },
        }]
        write_new(realm_path, json.dumps(realm, indent=2) + "\n")
        # The import has no credentials and the state directory remains private.
        # Keycloak runs under a different UID and needs to read its bind mount.
        realm_path.chmod(0o644)
    print("Private development Compose state prepared.")


def configure_providers(state):
    env_path = state / "compose.env"
    values = read_env(env_path)
    realm_endpoint = "/admin/realms/" + REALM
    admin_token = request(IDENTITY, "/realms/master/protocol/openid-connect/token", method="POST", form={
        "grant_type": "password", "client_id": "admin-cli",
        "username": values["HILTECH_KC_BOOTSTRAP_ADMIN_USERNAME"],
        "password": values["HILTECH_KC_BOOTSTRAP_ADMIN_PASSWORD"],
    })["access_token"]

    def admin(path, method="GET", body=None):
        return request(IDENTITY, realm_endpoint + path, method=method, token=admin_token, json_body=body)

    lookup = "/clients?clientId=hiltech-dev-provisioning"
    clients = admin(lookup)
    if not clients:
        admin("/clients", "POST", {
            "clientId": "hiltech-dev-provisioning", "enabled": True, "publicClient": False,
            "secret": values["HILTECH_KEYCLOAK_ADMIN_CLIENT_SECRET"],
            "standardFlowEnabled": False, "directAccessGrantsEnabled": False,
            "serviceAccountsEnabled": True, "protocol": "openid-connect",
        })
        clients = admin(lookup)
    [client] = clients
    [management] = admin("/clients?clientId=realm-management")
    account = admin(f"/clients/{client['id']}/service-account-user")
    roles = [admin(f"/clients/{management['id']}/roles/{role}") for role in ("manage-users", "query-users")]
    admin(f"/users/{account['id']}/role-mappings/clients/{management['id']}", "POST", roles)

    containers = subprocess.check_output([
        "sudo", "-n", "docker", "ps", "-q",
        "--filter", "label=com.docker.compose.project=hiltech-development",
        "--filter", "label=com.docker.compose.service=openfga",
    ], text=True).splitlines()
    if len(containers) != 1:
        raise RuntimeError("Expected one running development OpenFGA container.")
    address = subprocess.check_output([
        "sudo", "-n", "docker", "inspect", "--format",
        '{{(index .NetworkSettings.Networks "hiltech-development_private").IPAddress}}', containers[0],
    ], text=True).strip()
    if not re.fullmatch(r"[0-9.]+", address):
        raise RuntimeError("Development OpenFGA has no private IPv4 address.")

    class DevelopmentOpenFga:
        def request(self, method, path, body=None):
            return request(f"http://{address}:8080", path, method=method,
                           token=values["HILTECH_FGA_PRESHARED_KEY"], json_body=body)

    fga = DevelopmentOpenFga()
    stores = [store for store in pages(fga, "/stores", "stores") if store.get("name") == FGA_STORE]
    if len(stores) > 1:
        raise RuntimeError("Multiple development authorization stores require reconciliation.")
    store = stores[0] if stores else fga.request("POST", "/stores", {"name": FGA_STORE})
    store_id = checked_id(store.get("id"), "development store ID")
    model_path = ROOT / "infrastructure/coolify/staging/first-slice-model.generated.json"
    model_id = ensure_model(fga, store_id, validated_model(model_path))
    if not contextual_check(fga, store_id, model_id, True) or contextual_check(fga, store_id, model_id, False):
        raise RuntimeError("The development OpenFGA model failed its allow and deny checks.")
    values.update(HILTECH_FGA_STORE_ID=store_id, HILTECH_FGA_MODEL_ID=model_id)
    write_env(env_path, values)
    print("Development project authorization passed its contextual allow and deny checks.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("state", type=Path)
    commands = parser.add_subparsers(dest="command", required=True)
    init = commands.add_parser("initialize")
    init.add_argument("--api-host", required=True)
    init.add_argument("--auth-host", required=True)
    commands.add_parser("configure-providers")
    args = parser.parse_args()
    if args.command == "initialize":
        initialize(args.state, args.api_host, args.auth_host)
    else:
        configure_providers(args.state)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from None

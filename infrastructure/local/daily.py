#!/usr/bin/env python3
"""Run the local HILTECH design lab with persistent synthetic identities."""

import argparse
import hashlib
import json
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[2]
LOCAL = Path(__file__).resolve().parent
STATE = Path(os.environ.get("LOCALAPPDATA", Path.home() / ".local" / "state")) / "HiltechDailyDev"
API = "http://127.0.0.1:8080"
IDENTITY = "http://127.0.0.1:8081"
ISSUER = IDENTITY + "/realms/hiltech"
FGA = "http://127.0.0.1:8082"
ORGANIZATION = "6a4457b9-99e9-4d09-9649-2cc12458e5da"
DESIGNER = "eaab1c09-1cee-45ce-87ec-55d64b765abf"
VIEWER = "3cf8f257-2e09-47b0-a4e3-53f04ec4bc92"
USERS = ("design-admin", "design-viewer")
COMPOSE_KEYS = (
    "HILTECH_LOCAL_POSTGRES_ADMIN_PASSWORD", "HILTECH_LOCAL_APP_DB_PASSWORD",
    "HILTECH_LOCAL_KEYCLOAK_DB_PASSWORD", "HILTECH_LOCAL_OPENFGA_DB_PASSWORD",
    "HILTECH_LOCAL_KEYCLOAK_ADMIN_USERNAME", "HILTECH_LOCAL_KEYCLOAK_ADMIN_PASSWORD",
)
MARKER = "hiltech-daily-design-lab"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


HTTP = build_opener(ProxyHandler({}), NoRedirect())


def request(base, path, *, method="GET", token=None, json_body=None, form=None):
    headers = {"Accept": "application/json"}
    body = None
    if token:
        headers["Authorization"] = "Bearer " + token
    if json_body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(json_body).encode()
    elif form is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded"
        body = urlencode(form).encode()
    try:
        with HTTP.open(Request(base + path, headers=headers, data=body, method=method), timeout=15) as response:
            raw = response.read()
    except HTTPError as error:
        raise RuntimeError(f"Local service {base} returned HTTP {error.code} for {method} {path}") from None
    return json.loads(raw) if raw else None


def write_new(path, contents):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as fd:
        fd.write(contents)


def credentials():
    STATE.mkdir(parents=True, exist_ok=True)
    env_file = STATE / "compose.env"
    if not env_file.exists():
        write_new(env_file, "".join(
            f"{key}={'admin' if key.endswith('_USERNAME') else secrets.token_hex(30)}\n" for key in COMPOSE_KEYS
        ))
    values = dict(line.split("=", 1) for line in env_file.read_text(encoding="utf-8").splitlines())
    if set(values) != set(COMPOSE_KEYS) or any(not re.fullmatch(r"[a-zA-Z0-9_-]+", value) for value in values.values()):
        raise RuntimeError("The local Compose credentials file has unexpected keys or values.")
    accounts_file = STATE / "accounts.json"
    if not accounts_file.exists():
        write_new(accounts_file, json.dumps({user: secrets.token_urlsafe(21) for user in USERS}, indent=2) + "\n")
    accounts = json.loads(accounts_file.read_text(encoding="utf-8"))
    if set(accounts) != set(USERS) or any(not isinstance(password, str) or len(password) < 24 for password in accounts.values()):
        raise RuntimeError("The local design lab credentials file is invalid.")
    return env_file, values, accounts, accounts_file


def identity_subjects(values, accounts):
    token = request(IDENTITY, "/realms/master/protocol/openid-connect/token", method="POST", form={
        "grant_type": "password", "client_id": "admin-cli",
        "username": values["HILTECH_LOCAL_KEYCLOAK_ADMIN_USERNAME"],
        "password": values["HILTECH_LOCAL_KEYCLOAK_ADMIN_PASSWORD"],
    })["access_token"]
    users_path = "/admin/realms/hiltech/users"
    subjects = {}
    for user, password in accounts.items():
        lookup = users_path + "?" + urlencode({"username": user, "exact": "true"})
        matches = request(IDENTITY, lookup, token=token)
        if not matches:
            request(IDENTITY, users_path, method="POST", token=token, json_body={
                "username": user, "firstName": "Design Lab", "lastName": user.removeprefix("design-").title(),
                "email": f"{user}@hiltech.invalid", "enabled": True, "emailVerified": True,
                "attributes": {"hiltechLocalFixture": [MARKER]},
                "credentials": [{"type": "password", "value": password, "temporary": False}],
            })
            matches = request(IDENTITY, lookup, token=token)
        if len(matches) != 1 or matches[0].get("attributes", {}).get("hiltechLocalFixture") != [MARKER]:
            raise RuntimeError(f"The identity named {user} is not owned by the design lab.")
        identity = matches[0]
        if not identity["enabled"] or not re.fullmatch(r"[a-f0-9-]{36}", identity["id"]):
            raise RuntimeError(f"The design lab identity {user} is inactive or invalid.")
        subjects[user] = identity["id"]
    return subjects


def authorization_store():
    sys.path.insert(0, str(ROOT / "scripts" / "devops"))
    from bootstrap_hiltech_openfga import checked_id, ensure_model, pages, validated_model

    class LocalOpenFga:
        def request(self, method, path, body=None):
            return request(FGA, path, method=method, json_body=body)

    local = LocalOpenFga()
    stores = [store for store in pages(local, "/stores", "stores") if store.get("name") == MARKER]
    if len(stores) > 1:
        raise RuntimeError("Duplicate design lab OpenFGA stores require reconciliation.")
    store = stores[0] if stores else local.request("POST", "/stores", {"name": MARKER})
    store_id = checked_id(store.get("id"), "local store ID")
    model = validated_model(ROOT / "infrastructure" / "coolify" / "staging" / "first-slice-model.generated.json")
    return store_id, ensure_model(local, store_id, model)


def seed_members(compose, subjects, environment):
    variables = {"organization": ORGANIZATION, "designer": DESIGNER, "viewer": VIEWER, "issuer": ISSUER,
                 "designer_subject": subjects["design-admin"], "viewer_subject": subjects["design-viewer"]}
    command = [*compose, "exec", "-T", "postgres", "sh", "-c",
               'export PGPASSWORD="$HILTECH_APP_DB_PASSWORD"; exec psql "$@"', "daily-psql",
               "-X", "-h", "127.0.0.1", "-U", "hiltech_app", "-d", "hiltech", "-v", "ON_ERROR_STOP=1"]
    for key, value in variables.items():
        command.extend(("-v", f"{key}={value}"))
    subprocess.run(command, input=(LOCAL / "daily_seed.sql").read_bytes(), env=environment,
                   check=True, stdout=subprocess.DEVNULL)


def application_up():
    try:
        with socket.create_connection(("127.0.0.1", 8080), timeout=1):
            return True
    except OSError:
        return False


def await_ready(process):
    for _ in range(75):
        if process is not None and process.poll() is not None:
            break
        try:
            if request(API, "/actuator/health/readiness").get("status") == "UP":
                return
        except (OSError, RuntimeError):
            pass
        time.sleep(2)
    raise RuntimeError(f"The local API did not pass readiness. See {STATE / 'api.log'}.")


def await_issuer():
    for _ in range(60):
        try:
            discovery = request(IDENTITY, "/realms/hiltech/.well-known/openid-configuration")
        except (OSError, RuntimeError):
            time.sleep(2)
            continue
        if discovery.get("issuer") != ISSUER:
            raise RuntimeError("The local issuer does not match the design lab's loopback endpoint.")
        return
    raise RuntimeError("The local Keycloak realm did not publish its discovery document.")


def daily_api_is_owned(record, environment):
    pid, marker = record.get("pid"), record.get("marker")
    if not isinstance(pid, int) or pid < 1 or not isinstance(marker, str) or not re.fullmatch(r"[a-f0-9]{32}", marker):
        return False
    if os.name == "nt":
        command = subprocess.check_output(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
             f"(Get-CimInstance Win32_Process -Filter 'ProcessId={pid}').CommandLine"],
            env=environment, text=True,
        ).split()
    else:
        proc_file = Path(f"/proc/{pid}/cmdline")
        if not proc_file.is_file():
            return False
        command = proc_file.read_text().split("\0")
    return "-Dhiltech.daily.marker=" + marker in command


def launch_api(java, jar, environment, identity, restart):
    state_file = STATE / "api.json"
    if application_up():
        existing = json.loads(state_file.read_text(encoding="utf-8")) if state_file.exists() else {}
        if not daily_api_is_owned(existing, environment):
            raise RuntimeError("Port 8080 belongs to a process outside the design lab.")
        if not restart:
            if existing.get("identity") != identity:
                raise RuntimeError("Use --restart-api to apply a new build to the design lab.")
            await_ready(None)
            return
        os.kill(existing["pid"], signal.SIGTERM)
        for _ in range(30):
            if not application_up():
                break
            time.sleep(1)
        else:
            raise RuntimeError("The design lab API did not release port 8080.")
    options = {"start_new_session": True}
    if os.name == "nt":
        options = {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.DETACHED_PROCESS}
    marker = secrets.token_hex(16)
    with (STATE / "api.log").open("ab") as log:
        process = subprocess.Popen([java, "-Dhiltech.daily.marker=" + marker, "-jar", str(jar), "--server.address=127.0.0.1"],
                                   cwd=ROOT, env=environment, stdout=log, stderr=subprocess.STDOUT,
                                   stdin=subprocess.DEVNULL, **options)
    record = {"pid": process.pid, "identity": identity, "marker": marker}
    state_file.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
    await_ready(process)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="A locally built HILTECH Spring Boot JAR")
    parser.add_argument("--java", default=shutil.which("java"), help="Path to the repository's supported JDK java")
    parser.add_argument("--restart-api", action="store_true", help="Replace only the running design lab API")
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    if not args.java or not jar.is_file():
        raise RuntimeError("Supply the supported JDK and a built HILTECH Boot JAR.")
    with jar.open("rb") as fd:
        digest = hashlib.file_digest(fd, "sha256").hexdigest()
    env_file, values, accounts, accounts_file = credentials()
    clean = {key: val for key, val in os.environ.items() if not key.upper().startswith(
        ("HILTECH_", "SPRING_", "SERVER_", "MANAGEMENT_", "DOCKER_", "COMPOSE_", "OTEL_"))}
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        clean.pop(key, None)
    context = "desktop-linux" if os.name == "nt" else "default"
    docker = ["docker", "--context", context]
    endpoint = subprocess.check_output([*docker, "context", "inspect", context, "--format", "{{.Endpoints.docker.Host}}"],
                                       text=True, env=clean).strip()
    if endpoint not in ("npipe:////./pipe/dockerDesktopLinuxEngine", "unix:///var/run/docker.sock"):
        raise RuntimeError("The design lab requires a local Docker socket.")
    compose = [*docker, "compose", "--project-name", "hiltech-daily", "--env-file", str(env_file),
               "-f", str(LOCAL / "docker-compose.yml")]
    subprocess.run([*compose, "up", "-d", "--wait", "--wait-timeout", "180",
                    "postgres", "keycloak", "openfga-migrate", "openfga"], env=clean | values, check=True)
    await_issuer()
    subjects = identity_subjects(values, accounts)
    store, model = authorization_store()
    signing_key = hashlib.sha256((MARKER + values["HILTECH_LOCAL_APP_DB_PASSWORD"]).encode()).hexdigest()
    environment = clean | {
        "HILTECH_DB_URL": "jdbc:postgresql://127.0.0.1:5432/hiltech", "HILTECH_DB_USER": "hiltech_app",
        "HILTECH_DB_PASSWORD": values["HILTECH_LOCAL_APP_DB_PASSWORD"], "HILTECH_SERVER_PORT": "8080",
        "HILTECH_OIDC_ENABLED": "true", "HILTECH_OIDC_ISSUER_URI": ISSUER,
        "HILTECH_FGA_ENABLED": "true", "HILTECH_FGA_API_URL": FGA,
        "HILTECH_FGA_STORE_ID": store, "HILTECH_FGA_MODEL_ID": model,
        "HILTECH_ACTIVITY_CURSOR_SIGNING_KEY": signing_key, "HILTECH_APPROVAL_CURSOR_SIGNING_KEY": signing_key,
        "HILTECH_INBOX_CURSOR_SIGNING_KEY": signing_key,
    }
    launch_api(args.java, jar, environment, {"jar_sha256": digest, "store_id": store, "model_id": model}, args.restart_api)
    seed_members(compose, subjects, clean | values)
    subprocess.run([args.java, "-jar", str(jar), "provision-responsibility-administrator", ORGANIZATION,
                    DESIGNER, DESIGNER, "PEOPLE_ADMIN,PROJECT_ADMIN", MARKER, "false"],
                   cwd=ROOT, env=environment, check=True)
    print(f"Design lab ready at {API}. Issuer: {ISSUER}.")
    print(f"Synthetic account credentials: {accounts_file}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from None

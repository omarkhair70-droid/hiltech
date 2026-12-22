#!/usr/bin/env bash
# Back up and test-restore the three databases of the isolated dev project.
set -euo pipefail
umask 077

state=${1:?Usage: backup.sh PRIVATE_STATE_DIRECTORY}
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
compose=(sudo -n docker compose --project-name hiltech-development
         --env-file "$state/compose.env" -f "$here/compose.yaml")
container=$("${compose[@]}" ps -q postgres)
if [[ -z "$container" ]] || [[ $(sudo -n docker inspect --format \
    '{{index .Config.Labels "com.docker.compose.project"}}' "$container") != hiltech-development ]]; then
    echo "Development PostgreSQL is unavailable." >&2
    exit 1
fi

key="$state/backup-passphrase"
if [[ ! -e "$key" ]]; then
    (set -o noclobber; openssl rand -hex 48 > "$key")
fi
if [[ ! -f "$key" || "$(stat -c %a "$key")" != 600 ]]; then
    echo "The development backup passphrase must be private." >&2
    exit 1
fi

mkdir -p "$state/backups"
work=$(mktemp -d "$state/backups/.backup.XXXXXXXX")
restore_db=

postgres() {
    "${compose[@]}" exec -T postgres "$@"
}

cleanup() {
    if [[ -n "$restore_db" ]]; then
        postgres dropdb -U postgres --if-exists "$restore_db" >/dev/null
    fi
    rm -rf -- "$work"
}
trap cleanup EXIT

databases=(hiltech hiltech_keycloak hiltech_openfga)
for database in "${databases[@]}"; do
    postgres pg_dump -U postgres -Fc "$database" > "$work/$database.dump"
done
stamp=$(date -u +%Y%m%dT%H%M%SZ)
backup="$state/backups/hiltech-development-$stamp.tar.gpg"
tar -C "$work" -cf - -- "${databases[@]/%/.dump}" |
    gpg --batch --pinentry-mode loopback --passphrase-file "$key" --cipher-algo AES256 \
        --symmetric --output "$work/backup.gpg"
mkdir "$work/verify"
gpg --batch --pinentry-mode loopback --passphrase-file "$key" --decrypt "$work/backup.gpg" |
    tar -C "$work/verify" -xf -

for database in "${databases[@]}"; do
    case "$database" in
        hiltech) table=flyway_schema_history ;;
        hiltech_keycloak) table=realm ;;
        hiltech_openfga) table=authorization_model ;;
    esac
    candidate="dev_restore_${database}_${stamp,,}_$$"
    postgres createdb -U postgres -T template0 "$candidate"
    restore_db=$candidate
    postgres pg_restore -U postgres --single-transaction --exit-on-error --no-owner --no-privileges \
        -d "$restore_db" < "$work/verify/$database.dump"
    restored=$(postgres psql -XAt -U postgres -d "$restore_db" -c "SELECT count(*) FROM $table")
    [[ "$restored" =~ ^[1-9][0-9]*$ ]]
    printf '%s restored with %s rows in %s\n' "$database" "$restored" "$table"
    postgres dropdb -U postgres "$restore_db"
    restore_db=
done
mv -- "$work/backup.gpg" "$backup"
sha256sum -- "$backup"

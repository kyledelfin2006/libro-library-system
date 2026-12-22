#!/usr/bin/env bash
# Back up the PostgreSQL database to a compressed custom-format dump
# and prune old local copies.
#
# Usage: scripts/backup.sh
# Environment (from the private .env):
#   LIBRO_DATA_DIR       block-volume mount; dumps go to $LIBRO_DATA_DIR/backups unless LIBRO_BACKUP_DIR is set
#   LIBRO_BACKUP_KEEP    number of local dumps to keep (default 7)
#   LIBRO_BACKUP_AGE_RECIPIENT  age public key (age1...); when set, the dump is encrypted to it and written as
#                        .dump.age. The private key belongs off this host; restore.sh reads it from
#                        LIBRO_BACKUP_AGE_IDENTITY. Dumps hold emails and password hashes, so set it in production.
#   LIBRO_BACKUP_REQUIRE_ENCRYPTION=1  refuse to write an unencrypted dump
set -euo pipefail
# shellcheck disable=SC1091
. "$(dirname "${BASH_SOURCE[0]}")/common.sh"

load_env
require_vars POSTGRES_USER POSTGRES_DB LIBRO_DATA_DIR

dir="${LIBRO_BACKUP_DIR:-$LIBRO_DATA_DIR/backups}"
keep="${LIBRO_BACKUP_KEEP:-7}"
mkdir -p "$dir"
chmod 700 "$dir" 2>/dev/null || true

recipient="${LIBRO_BACKUP_AGE_RECIPIENT:-}"
name="libro-$(date -u +%Y%m%dT%H%M%SZ).dump"
if [ -n "$recipient" ]; then
  command -v age >/dev/null 2>&1 || die "LIBRO_BACKUP_AGE_RECIPIENT is set but the age tool is not installed"
  name="$name.age"
elif [ "${LIBRO_BACKUP_REQUIRE_ENCRYPTION:-0}" = "1" ]; then
  die "LIBRO_BACKUP_REQUIRE_ENCRYPTION=1 but LIBRO_BACKUP_AGE_RECIPIENT is not set"
else
  log "WARNING: writing an UNENCRYPTED dump; set LIBRO_BACKUP_AGE_RECIPIENT to encrypt backups at rest"
fi
tmp="$dir/$name.partial"

# Dump through the running database container. -Fc is compressed and restorable with pg_restore. With a recipient the
# plaintext only ever exists in the pipe, never on disk.
log "Dumping $POSTGRES_DB to $dir/$name"
if [ -n "$recipient" ]; then
  dump_ok=0
  compose exec -T db pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc | age -r "$recipient" > "$tmp" && dump_ok=1
else
  dump_ok=0
  compose exec -T db pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc > "$tmp" && dump_ok=1
fi
if [ "$dump_ok" -ne 1 ]; then
  rm -f "$tmp"
  die "pg_dump failed"
fi
[ -s "$tmp" ] || { rm -f "$tmp"; die "pg_dump produced an empty file"; }
# Only a complete dump gets its final name, so a half-written file is never mistaken for a backup.
mv "$tmp" "$dir/$name"
chmod 600 "$dir/$name" 2>/dev/null || true

# Keep the newest N local dumps, encrypted or not. One of the two patterns may match nothing, which makes ls exit
# non-zero; that is expected, so it must not stop the script under pipefail.
# shellcheck disable=SC2012
{ ls -1t "$dir"/libro-*.dump "$dir"/libro-*.dump.age 2>/dev/null || true; } \
  | tail -n +"$((keep + 1))" | while read -r old; do rm -f "$old"; done

log "Backup complete: $dir/$name ($(wc -c < "$dir/$name") bytes)"
printf '%s\n' "$dir/$name"

#!/bin/sh
# Creates the secret files docker-compose.yml needs, in secrets/ next to this script:
#
#   sh init-secrets.sh           secrets/db_password and secrets/jwt_secret, random
#   sh init-secrets.sh --oidc    also secrets/oidc_client_secret, read from the terminal
#
# Never overwrites an existing file: the database password is applied only when the database
# volume is first created, so replacing it later just locks the server out. Delete a file by
# hand if you really mean to replace it (infra/README.md says what that does).
#
# Needs openssl. POSIX sh; no bash required.

set -eu

oidc=false
case "${1:-}" in
  '') ;;
  --oidc) oidc=true ;;
  *) echo "usage: sh init-secrets.sh [--oidc]" >&2; exit 2 ;;
esac

command -v openssl > /dev/null 2>&1 || { echo "init-secrets.sh: openssl not found" >&2; exit 1; }

dir="$(cd "$(dirname "$0")" && pwd)/secrets"
umask 077
mkdir -p "$dir"
chmod 0700 "$dir"

exists() {
  if [ -e "$dir/$1" ]; then
    echo "kept     secrets/$1 (exists)"
    return 0
  fi
  return 1
}

# Writes stdin to $dir/$1. noclobber (set -C) makes "does it exist" and "create it" one
# step, so a file that appeared after the exists check is not overwritten either.
write_secret() {
  ( set -C; cat > "$dir/$1" ) || { echo "init-secrets.sh: could not create secrets/$1" >&2; return 1; }
  # Readable by both containers' users (postgres in db, UID 10001 in server); the 0700 on
  # the directory keeps other users of this machine out.
  chmod 0444 "$dir/$1" || return 1
  echo "created  secrets/$1"
}

exists db_password || openssl rand -base64 32 | write_secret db_password
exists jwt_secret || openssl rand -base64 48 | write_secret jwt_secret

if $oidc; then
  if ! exists oidc_client_secret; then
    printf 'Client secret from the identity provider (not echoed): ' >&2
    if [ -t 0 ]; then
      trap 'stty echo' EXIT INT TERM
      stty -echo
    fi
    IFS= read -r client_secret || true
    if [ -t 0 ]; then stty echo; fi
    echo >&2
    if [ -z "$client_secret" ]; then
      echo "init-secrets.sh: empty client secret, nothing written" >&2
      exit 1
    fi
    printf '%s' "$client_secret" | write_secret oidc_client_secret
    client_secret=
  fi
fi

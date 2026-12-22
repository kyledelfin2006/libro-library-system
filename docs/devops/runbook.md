# Operations Runbook: Single-VM Deployment

Step-by-step provisioning, deployment, backup, and recovery for the single-VM demo described in [CI/CD and DevOps](ci-cd.md). The scripts named here live in [`scripts/`](../../scripts/) and were exercised against a local Docker stack. Adapt the provider-specific VM and network steps to the host you provision.

Audit events introduced in V7 are retained indefinitely, and since V11 the table is append-only: database triggers refuse UPDATE, DELETE, and TRUNCATE for every role, including the application's. There is no automatic purge job; normal database backups include `audit_event`. A retention purge must be a reviewed change run by the database owner that disables `audit_event_append_only` (and `audit_event_no_truncate`) inside one transaction, deletes, and re-enables them.

## 1. Before you start

- **Cost and availability.** Check the selected VM plan's current pricing, limits, and availability. Configure a budget alert if the provider offers one, and do not assume promotional capacity is persistent.
- **Capacity.** Select a Linux ARM64 VM with enough CPU, memory, and persistent storage for the API, PostgreSQL, backups, and demo data.
- **Host name.** The proxy needs a DNS name that resolves to the VM's public IP. A free option is a dynamic DNS name (for example DuckDNS) or a wildcard-IP name such as `203-0-113-10.sslip.io`. Use the same value for `LIBRO_DOMAIN`.

## 2. Provision the VM

1. Create an ARM64 Linux VM with a stable public IP and an Ubuntu LTS image.
2. Attach persistent storage for database data and backups, mount it at `/mnt/libro` (for example, format it as ext4 and add it to `/etc/fstab` with `nofail`). Then create the data directory for PostgreSQL's Alpine user:

   ```bash
   sudo mkdir -p /mnt/libro/postgres /mnt/libro/backups
   sudo chown 70:70 /mnt/libro/postgres
   ```

3. **Network.** In the provider firewall or security group, allow ingress TCP **80** and **443** from `0.0.0.0/0` and TCP **22 from your own IP only**. Do not open 5432, 8080, or 9091. Configure and persist the host firewall to allow only the required ports.
4. Install Docker Engine with the Compose plugin (**Compose 2.24 or newer**), `git`, and `curl`, and add your deploy user to the `docker` group.

## 3. Configure secrets

Clone the repository (for example to `/opt/libro`) and create the private environment file. It must be readable only by the deploy user; `scripts/deploy.sh` refuses to run otherwise.

```bash
cd /opt/libro
cp .env.example .env
chmod 600 .env
```

| Variable | Value |
| --- | --- |
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | Your own database name, role, and a random password of at least 16 characters (`openssl rand -base64 24`). `deploy.sh` rejects placeholders such as `change_me`/`change_role` and well-known role names (`LIBRO_ALLOW_WEAK_DB_PASSWORD=1` bypasses it for throwaway rehearsals) |
| `LIBRO_SEED_DEMO` | Set to `1` only on the public demo host: `deploy.sh` then creates the demo student (published password) and `smoke.sh` logs in as it. It requires `LIBRO_DEMO_LOCKED_ACCOUNTS=2025-0001,2025-0002`, which stops visitors changing or deleting the demo accounts. Unset on a real deployment, the login steps of the smoke test are skipped unless `SMOKE_UNIVERSITY_ID` and `SMOKE_PASSWORD` are supplied |
| `LIBRO_JWT_SECRET_BASE64` | `openssl rand -base64 32`. To rotate it without signing anyone out, see section 6 |
| `LIBRO_BACKUP_AGE_RECIPIENT`, `LIBRO_BACKUP_REQUIRE_ENCRYPTION` | An [age](https://age-encryption.org) public key (`age1...`) and `1`: every dump is then encrypted, and an unencrypted dump is refused. Install `age` on the VM (`sudo apt install age`), generate the key pair on another machine (`age-keygen -o libro-backup.key`), and keep the private key off the VM |
| `LIBRO_ADMIN_PASSWORD_HASH` | BCrypt hash of a **strong, unique** password for the seeded `0000-0001` account (see below) |
| `LIBRO_BOOTSTRAP_LIBRARIAN_*` | All five values, with a BCrypt hash of a strong, unique librarian password |
| `LIBRO_DOMAIN` | The public host name from step 1 |
| `LIBRO_DATA_DIR` | `/mnt/libro` |
| `LIBRO_API_DOCS_ENABLED` | `true` for the synthetic-data demo (Swagger UI), otherwise `false` |

Generate a BCrypt hash without storing the password. The command prompts for it, and the `sed` turns the `$2y$` prefix into the `$2a$` form Spring and the Flyway check accept. **Single-quote the result in `.env`**, because hashes contain `$`:

```bash
docker run --rm -it httpd:2.4-alpine htpasswd -nBC 10 "" | tr -d ':\n' | sed 's/^\$2y/$2a/'
```

Choose unique staff passwords for the deployment; see [Demo Accounts](../guides/demo-accounts.md). Keep them in a password manager, not in the repository.

## 4. First deploy

```bash
scripts/deploy.sh
```

The script runs preflight checks, builds the image on the VM, starts the stack, waits for health, creates the demo student (only when `LIBRO_SEED_DEMO=1`), and runs the smoke test. Then load the rest of the demo data (it prompts for the librarian password and never stores it):

```bash
scripts/seed-demo.sh
```

Browse `https://<LIBRO_DOMAIN>/readyz`, and `/swagger-ui.html` if docs are enabled.

## 5. Backups and restore

Schedule a nightly backup and keep the dump count small (the volume is shared with the database):

```bash
# crontab -e
0 3 * * * cd /opt/libro && scripts/backup.sh >> /mnt/libro/backups/backup.log 2>&1
```


**Rehearse a restore before relying on it:**

```bash
scripts/backup.sh                          # prints the dump path
# Encrypted dumps (.dump.age) need the private key, copied to the VM only for the restore and removed afterwards:
LIBRO_BACKUP_AGE_IDENTITY=/root/libro-backup.key \
  scripts/restore.sh /mnt/libro/backups/libro-<timestamp>.dump.age
```

Dumps contain email addresses and password hashes. With `LIBRO_BACKUP_AGE_RECIPIENT` set, `backup.sh` encrypts each dump in the pipe, so the plaintext never touches the disk, and `restore.sh` decrypts the same way. Without it, `backup.sh` logs a warning; set `LIBRO_BACKUP_REQUIRE_ENCRYPTION=1` to make that an error.

The restore asks you to type the database name, takes a safety backup, replaces the data in one transaction, restarts the app, and waits for health.

## 6. Updating and rolling back

- **Update.** `git pull`, then `scripts/deploy.sh`. It backs up first, records the previous image, and rolls back on a failed health check or smoke test.
- **Web UI.** Automated deployment installs the UI for you. By hand, build it on any machine with Node 24 (`cd ui && npm ci && npm run build`) and run `tar -C ui/dist -czf - . | ssh <deploy-user>@<host> 'cd /opt/libro && scripts/install-ui.sh'`, or build in `/opt/libro/ui` directly. Caddy serves `ui/dist` from its bind mount, so no restart is needed.
- **Metrics (optional).** `docker compose -f docker-compose.yml -f infra/docker-compose.prod.yml --env-file .env --profile metrics up -d prometheus grafana` starts Prometheus and Grafana, both on loopback. View Grafana through an SSH tunnel (`ssh -L 3000:127.0.0.1:3000 <deploy-user>@<host>`, then open `http://localhost:3000`). Grafana has no login (anonymous read-only, no admin user), which is why it must stay on loopback; never publish its port.
- **Rotate the JWT key.** Move the current `LIBRO_JWT_SECRET_BASE64` value into `LIBRO_JWT_PREVIOUS_SECRETS_BASE64`, set a new key (`openssl rand -base64 32`), and run `scripts/deploy.sh`. Existing tokens keep working; after 15 minutes remove the old key and deploy again. If the key leaked, skip the previous-key step so every session ends at once.
- **Alerts.** The `metrics` profile loads `infra/metrics/alerts.yml` (failed-login bursts, throttled sign-ins, rate-limit rejections, password-reset bursts, API down). Firing alerts show at `http://127.0.0.1:9090/alerts` through the same SSH tunnel style (port 9090); add an Alertmanager to deliver them.
- **Manual rollback.** The previous image tag is in `/mnt/libro/state/previous-image`. A script rollback restarts it; if the failed release applied a Flyway migration, restore the pre-deploy backup instead, because migrations are forward-only.
- **Never** run `docker compose down -v`; it deletes the database volume.

## 7. Enable automated deployment

[`cd.yml`](../../.github/workflows/cd.yml) publishes an ARM64 image after every successful CI run on `main`. It deploys only after you complete this one-time setup, so do it after the manual first deploy in section 4 works.

1. **Make the package pullable.** After the first publish, open the `libro-api` package on GitHub and set its visibility to **public**, because the VM pulls the image without credentials and the deploy job's `gh attestation verify` reads it anonymously. The image contains no secrets. Each published digest carries signed build provenance and a CycloneDX SBOM; the deploy job refuses any image whose provenance was not signed by this repository's `cd.yml`. Verify one by hand with `gh attestation verify oci://<image>@sha256:<digest> --repo <owner>/<repo>`.
2. **Create a deploy key.** On your machine run `ssh-keygen -t ed25519 -N "" -f libro_deploy`, append `libro_deploy.pub` to `~/.ssh/authorized_keys` of the deploy user on the VM, and keep the private key only for the next step. The user must be in the `docker` group, and the repository must be cloned at `/opt/libro` with its `.env` in place.
3. **Pin the host key.** Run `ssh-keyscan -t ed25519 <host>` and compare the fingerprint with `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` run on the VM before trusting it.
4. **Create the environment.** In the repository settings add a `production` environment with **required reviewers** (yourself), and configure the four SSH secrets the workflow reads: VM host, deploy user, private key, and verified host key. Delete the local key files afterwards.
5. **Turn it on.** Set the deployment-enable repository variable used by the workflow to `true`. Each successful `main` build then waits for your approval before deploying.
6. **Protect `main`.** Require the `unit-test`, `integration-test`, `security-scan`, `ui-test`, and `e2e-test` checks in the branch rule, so only validated API and UI commits can be released.

A manual **Run workflow** releases only `main`, and only a commit with a successful CI run. Keep manual approval until you have rehearsed a restore and a rollback on the VM. To pause deployments, disable the deployment-enable repository variable; image publishing continues.

## 8. Troubleshooting

### Recover a locked-out librarian

The API deliberately cannot reset a librarian account. On the VM, take a backup before changing its database row:

```bash
cd /opt/libro
scripts/backup.sh
```

Confirm the backup path printed by the script. Generate a temporary BCrypt hash in the terminal; the password is prompted for and is not written to the repository or shell history. The command captures the hash without printing it:

```bash
hash=$(docker run --rm -it httpd:2.4-alpine htpasswd -nBC 10 "" | tr -d ':\r\n' | sed 's/^\$2y/\$2a/')
read -r -p 'Librarian university ID: ' librarian_id
[[ "$librarian_id" =~ ^[0-9]{4}-[0-9]{4}$ ]] || { echo 'Invalid ID' >&2; exit 1; }
```

Load the private `.env` values needed by Compose, then update only that librarian row. Check that `UPDATE 1` is printed; `UPDATE 0` means the ID was wrong and no account changed. The SQL is sent through standard input, keeping the hash out of the command line and shell history:

```bash
set -a; source .env; set +a
printf "UPDATE users SET password_hash='%s', must_change_password=true WHERE university_id='%s' AND user_role='LIBRARIAN';\n" "$hash" "$librarian_id" \
  | docker compose exec -T db psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1
unset hash
```

Have the librarian log in with the temporary password and change it through `PUT /app/users/{universityId}/password`. The login response's `mustChangePassword` flag becomes false after that change. This flag guides the client; the backend does not block other routes while it is true, and already issued JWTs remain usable until their normal expiry plus clock skew.

| Symptom | Check |
| --- | --- |
| Deploy stops at preflight | The message names the missing variable, file mode, or directory |
| `db` restarts with a permissions error | `/mnt/libro/postgres` must be owned by UID 70 |
| Caddy cannot get a certificate | DNS must point at the VM and ports 80/443 must be reachable (provider firewall and host firewall) |
| Rate limits hit every visitor | Confirm the app sees real client addresses; the override sets `native` forwarded headers and the app port must stay on loopback |
| Smoke test fails at login | On the demo host, set `LIBRO_SEED_DEMO=1` or run `scripts/seed-demo.sh --patrons-only`; elsewhere pass `SMOKE_UNIVERSITY_ID` and `SMOKE_PASSWORD`. Then check `docker compose logs app` |

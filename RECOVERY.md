# Recover a Roughtime signing identity

Use this procedure when replacing a machine, resealing a credential or
recovering from a lost server password. The goal is a fresh signed response
that verifies under the **original public key trusted by clients**.

Never run `make -f bootstrap.mk secrets`, `clojure -X:make-backup-key`,
`make -f server.mk provision-p384` or `--provision-identity` during recovery.
Those commands create new material.

Both recovery paths support Ed25519 and experimental P-384. Keep each
host's backups separate. The verifier checks the original Base64 pin
and reads the signing type from `longterm.pub`. A missing type denotes
legacy Ed25519. P-384 files carry `:public-key-type "ecdsa-p384"`.

On a dedicated P-384 host use the same restore and reseal steps. Skip the
Ed25519 nginx, firewall and Go checks. Select the P-384 unit before enabling
the service as described in step 3. For a local P-384 restore, follow steps
1 and 2, then use the [development setup](#restore-a-local-p-384-identity) below.

## 1. Prepare the inputs

First preserve the original backup and any surviving installation. If the
service exists, stop it with `make -f server.mk server-stop` before changing
files. On a replacement host, follow [deployment steps 1–3](DEPLOY.md#1-initial-server-setup).
Run the commands below in Bash from the server checkout. Stop on any error.

Use a private backup directory with **copies** of the following files,
stored together by filename. For a simple reseal on a surviving host, use
the current three artifacts from the stopped service. The Bailey keychain
can change at rotation. See the [backup checklist](DEPLOY.md#save-the-recovery-material).

| Required in both paths | Where to find it |
|---|---|
| `bailey-keychain.encrypted` | Original server's `/opt/roughtime/artifacts/` |
| `longterm.prv.bytes` | Same directory, from the matching backup |
| `longterm.pub` | Same directory |
| `backup_pub.key` | Original checkout's `resources/tempel_server_keys/` or the deployed JAR's `tempel_server_keys/` |

The backup public key belongs to Bailey. The Roughtime public key identifies
the service to clients. Obtain the latter from an independent trusted record,
such as a client's server list. Use its Base64 value for `EXPECTED_PUBKEY`.

For path 2A, prepare the following on the destination. For path 2B, prepare
it on the trusted recovery machine. Use a new directory each time. On a
workstation without `/dev/shm`, choose a private staging path on encrypted
storage instead.

```bash
set -euo pipefail
umask 077
read -r -p 'Original Roughtime public key (Base64): ' EXPECTED_PUBKEY
read -r -p 'Directory containing backup copies: ' BACKUP
STAGE=/dev/shm/roughtime-secrets
mkdir -m 700 "$STAGE"
```

Choose **one** path. If the server keychain or encrypted signing key is
missing, locate another backup. Neither password can recreate those files.

## 2A. The original server password is available

Use the four files above and the original 32-byte `password.bytes`. If you
saved only the Base64 display, first decode it in your private working copy.
On Linux, the following prompt hides the value and refuses to overwrite
an existing password file. Skip this block if you have the binary file.

```bash
read -r -s -p 'Saved Base64 server password: ' encoded
echo
(set -C; printf '%s' "$encoded" | base64 --decode > "$BACKUP/password.bytes")
unset encoded
```

Stage the five files and verify them.

```bash
install -m 600 "$BACKUP"/{password.bytes,backup_pub.key,bailey-keychain.encrypted,longterm.prv.bytes,longterm.pub} "$STAGE/"
clojure -M:recovery verify "$STAGE" "$EXPECTED_PUBKEY"
```

Verification unlocks the keychain, decrypts the signing key and mints a
temporary certificate verified against the trusted key. It leaves all files
unchanged. Continue to [local P-384 restore](#restore-a-local-p-384-identity)
or step 3 for a systemd deployment.

## 2B. The server password is lost

Use a trusted recovery machine with the server checkout and Clojure
dependencies. Keep the offline key and admin password off the replacement host.

Add `OFFLINE_backup_keychain.enc` to the four working copies. Explicitly
generate a **replacement server password** in the empty staging directory.
The recovery command requires you to supply it. Enter the original admin
backup password at the prompt. Like Bailey, the tool also accepts
`TEMPEL_ADMIN_PASSWORD` for automation.

```bash
(set -C; head -c 32 /dev/urandom > "$STAGE/password.bytes")
clojure -M:recovery recover-offline "$BACKUP" "$STAGE" "$EXPECTED_PUBKEY"
```

The command checks that the offline key matches `backup_pub.key`, opens the
original Bailey keychain and encrypts that same keychain under the replacement
password and original backup public key. It verifies the signing identity
before publishing the files. It refuses to overwrite any output.

Save the **new password and updated encrypted keychain together** in the
secure backup. Transfer only the five staged files to a fresh 0700 staging
directory on the destination over a secure channel. Preserve the original
backup separately until recovery is verified.

### Restore a local P-384 identity

In an empty P-384 development checkout, point `STAGE` at the verified
five-file directory from either recovery path. Use the original trusted
Base64 pin in `EXPECTED_PUBKEY`. Start with new directories to avoid
overwriting a live identity.

```bash
set -euo pipefail
clojure -M:recovery verify "$STAGE" "$EXPECTED_PUBKEY"
mkdir -m 700 artifacts secrets
mkdir -p logs resources
mkdir resources/tempel_server_keys
install -m 600 "$STAGE"/{bailey-keychain.encrypted,longterm.prv.bytes,longterm.pub} artifacts/
install -m 400 "$STAGE/password.bytes" secrets/
install -m 600 "$STAGE/backup_pub.key" resources/tempel_server_keys/
clojure -M:run --key-type ecdsa-p384 --port 5319
```

From a second Bash terminal in the P-384 client checkout, use the same trusted
pin. Confirm that the verified `:response-version` is `2147484548` and
preserve the current backup before removing working copies.

```bash
read -r -p 'Original Roughtime public key (Base64): ' EXPECTED_PUBKEY
clojure -M:run --address 127.0.0.1:5319 --public-key "$EXPECTED_PUBKEY" --version-no 0x80000384
```

## 3. Restore the systemd service

On the destination, use `STAGE=/dev/shm/roughtime-secrets` and the trusted
`EXPECTED_PUBKEY` from step 1. Restore the original backup public resource
before building. Bailey loads this file
from the JAR and uses it again during key rotation. Git ignores it. A saved
password alone cannot confirm which offline key corresponds to this file.
Use the copy from the original installation.

```bash
set -euo pipefail
STAGE=/dev/shm/roughtime-secrets
ARTIFACTS=/opt/roughtime/artifacts
clojure -M:recovery verify "$STAGE" "$EXPECTED_PUBKEY"
RESOURCE=resources/tempel_server_keys/backup_pub.key
if [[ -e "$RESOURCE" || -L "$RESOURCE" ]]; then
    cmp "$STAGE/backup_pub.key" "$RESOURCE"
else
    install -D -m 644 "$STAGE/backup_pub.key" "$RESOURCE"
fi
```

On a **replacement machine**, build the service with the restored resource.
This target pulls the latest code and replaces the deployed build. Skip it
when resealing on an existing host whose JAR already contains the original
backup public key.

```bash
make -f server.mk install-jar
```

For a replacement machine use an empty artifacts directory. The following
commands refuse existing files. On a surviving server, if you are only
resealing the original password, compare the three installed files with
the staged copies and skip this installation when they match. For a changed
keychain, preserve a separate copy of the old directory and credential
before moving the old files aside. Keep the service stopped.

```bash
for file in bailey-keychain.encrypted longterm.prv.bytes longterm.pub; do
    sudo test ! -e "$ARTIFACTS/$file"
    sudo test ! -L "$ARTIFACTS/$file"
done
sudo install -o roughtime -g roughtime -m 600 \
    "$STAGE"/{bailey-keychain.encrypted,longterm.prv.bytes,longterm.pub} "$ARTIFACTS/"
```

Check that all three files are installed. Resealing verifies the staged
identity and checks for differences with installed files and the checkout's
backup resource. It then encrypts the supplied password and checks that it
decrypts to the original bytes before publishing the credential. It never
generates a password. `verify-secrets` alone checks only systemd decryption.

```bash
for file in bailey-keychain.encrypted longterm.prv.bytes longterm.pub; do
    sudo cmp "$ARTIFACTS/$file" "$STAGE/$file"
done
make -f bootstrap.mk reseal-secrets EXPECTED_PUBKEY="$EXPECTED_PUBKEY"
make -f bootstrap.mk verify-secrets
```

On the P-384 host, follow [service selection after recovery](DEPLOY.md#select-the-service-after-provisioning-or-recovery)
to install the drop-in, enable the service and verify the original P-384 pin.
For Ed25519 run `make -f server.mk server-enable`.

## 4. Verify and clean up

Check a fresh response against the original client key. For P-384 use the
signed loopback check in step 3. For Ed25519, with the
[Go probe prerequisites](README.md#pre-deploy-interoperability-check)
installed, run this on the server to check the default service port.

```bash
make -f server.mk predeploy-running RT_PORT=12002 RT_VERSIONS=draft-12 RT_PUBKEY="$EXPECTED_PUBKEY"
```

If verification fails, stop the service and investigate the staged set
and service logs. Keep the original backups and public key unchanged.
After success, confirm your offline backup is current, then run
`make -f bootstrap.mk clean-secrets` on each machine using the default
staging path. Remove any separate temporary working copies securely.

For P-384, restore the [single-port proxy](DEPLOY.md#p-384-udp-proxy) and
verify UDP 5319 with the original P-384 pin before reopening access.

For Ed25519, after restoring nginx and the firewall rules, [verify signed replies from
another machine](DEPLOY.md#test-from-another-machine) with the original key.
Check UDP 2002 and, if RFC v1 was deployed, UDP 5319 as well.

For a local rehearsal with disposable credentials, run
[`clojure -M:recovery-test`](README.md#provisioning-and-recovery).

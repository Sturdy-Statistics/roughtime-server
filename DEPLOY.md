# Deploying the Sturdy Statistics Roughtime Server

This guide covers deploying the server to an Amazon Linux 2023 instance.
It *may* work on other RHEL-based instances, but this has not been tested.

**For the dedicated P-384 host**, use [P-384 service selection](#p-384-service-selection).

**For an existing Ed25519 server**, follow [Subsequent updates](#subsequent-updates)
and [add the second listener](#upgrade-an-existing-proxy). Keep the existing
credentials, signing identity and UDP 2002 rule.

**Before advertising RFC v1**, verify the [candidate JAR](README.md#testing-a-specific-build) passes
**12 of 12** unfiltered probes, including strict `v1`. An older server
can answer a v1 offer with a signed draft. Opening UDP 5319 alone cannot enable v1.
This deployment guide covers the existing Ed25519 service. The current
development [dependency](deps.edn) uses a sibling protocol checkout
until the next release. The experimental P-384 service uses a separate host.

### P-384 service selection

Use this only on the **dedicated P-384 host**. Both hosts use the service name
`roughtime`, their own credentials and a loopback listener on UDP 12002. Keep
the production Ed25519 host on the standard unit. Use the
[single-listener proxy](#p-384-udp-proxy) for P-384. Sections 2 and 3 cover
the two-port Ed25519 deployment.

#### First installation only

Start from the P-384 server checkout with its matching protocol dependency.
Use the existing [host setup](#1-initial-server-setup) and
[credential procedure](#4-provision-credentials-on-a-new-server) on this
new host. Save its recovery material separately, including the original
`backup_pub.key` that belongs in every JAR for this host. Leave public
ingress closed. Skip the Ed25519 provisioning command in step 5.

On a **fresh host only**, with the service stopped, stage the P-384 build
and explicitly create its signing identity. The install target pulls the
current branch and builds the JAR on this host.

```bash
make -f server.mk install-jar &&
make -f server.mk provision-p384
```

The transient job runs the staged JAR as `roughtime` with the installed
encrypted credential and `--key-type ecdsa-p384 --provision-identity`.
It exits without starting the UDP service. Record the printed `:b64` key
independently, check `:public-key-type "ecdsa-p384"` and back up the
[three signing artifacts](#initial-deploy) before enabling the service.
On failure, stop and inspect the files. Never rerun provisioning to
repair a partial installation or restore an identity.

#### Select the service after provisioning or recovery

With the service stopped and the P-384 identity in place, run

```bash
make -f server.mk server-install-p384
sudo systemctl cat roughtime.service
```

This installs the [shared unit](conf/roughtime.service) and a [systemd
drop-in](conf/p384.conf) at `/etc/systemd/system/roughtime.service.d/10-p384.conf`.
Check for `ROUGHTIME_KEY_ARGS=:key-type ecdsa-p384` in the drop-in. The
installer verifies the unit and reloads systemd. It leaves the service stopped
and never generates keys. Ordinary upgrades preserve the drop-in. Repeat this
step when restoring onto a replacement P-384 host.

Without a drop-in, the empty argument list keeps the original Ed25519 command
line compatible with older JARs. A missing or mismatched identity causes
startup to fail. Never enable provisioning in the persistent service.

After checking the unit and backup, run `make -f server.mk server-enable`.
Confirm a signed response against the saved pin on `127.0.0.1:12002`.
Use the [P-384 client command](README.md#experimental-p-384-identity) with
port `12002` and require signed version `2147484548`. The Go checks below
cover Ed25519. For subsequent P-384 releases use the existing `deploy`
target without either provisioning command.

### P-384 UDP proxy

On the dedicated host, first verify the P-384 backend on `127.0.0.1:12002`.
Keep public ingress closed. The [P-384 snippet](conf/nginx-roughtime-p384.conf)
forwards **UDP 5319 only** to that backend. Use the same top-level stream
include as the Ed25519 host. Add it once in `/etc/nginx/nginx.conf` outside
`http {}`, or add just the include inside an existing `stream {}` block.

```nginx
stream {
    include /etc/nginx/stream.conf.d/*.conf;
}
```

Run the following from the server checkout. This replaces the managed
`roughtime_serve.conf` even if a previous copy is newer. Preserve any local
edits outside the include directory first. Use only the P-384 target here.
The generic `nginx` and `nginx-config` targets are for the two-port host.

```bash
make -f bootstrap.mk nginx-config-p384
```

The target checks the configuration with [`nginx -T`](https://nginx.org/en/docs/switches.html)
and confirms that nginx loaded the JSON log format and proxy files. It
leaves the running process alone. Stop on any error. Check the full
`sudo nginx -T` output for other snippets listening on UDP 2002 or 5319.

After a successful check, run `make -f bootstrap.mk nginx-enable` on a
fresh installation. If nginx is already running, reload with
`make -f bootstrap.mk nginx-test`. Inspect the live UDP sockets.

```bash
sudo ss -lunp '( sport = :2002 or sport = :5319 or sport = :12002 )'
```

Expect nginx on UDP 5319, Java on `127.0.0.1:12002` and no listener on 2002.

#### Verify P-384 on port 5319

In the P-384 client checkout on the host, set `P384_KEY` to the independently
saved Base64 public key and check the proxy on loopback.

```bash
clojure -M:run --address 127.0.0.1:5319 --public-key "$P384_KEY" --version-no 0x80000384
```

Require signed `:response-version 2147484548` and `:radi-micros 10000000`.
For the first external test, allow only UDP 5319 from the test client's
public IPv4 address (`/32`). Keep 2002 and 12002 closed. On that client
use the same trusted key and set `HOST` to the P-384 host's address.

```bash
clojure -M:run --address "${HOST}:5319" --public-key "$P384_KEY" --version-no 0x80000384
```

Confirm the same signed version and radius before broadening access, then
repeat the check. The stream access log should show `server_port` 5319
and `upstream_addr` of `127.0.0.1:12002`.

## 🛡️ Security Architecture: Sturdy Statistics Roughtime Server

This deployment uses systemd credentials and sandboxing, with TPM 2.0
support on compatible hosts.

| Feature               | Protection  Mechanism                                                                                   |
|-----------------------|---------------------------------------------------------------------------------------------------------|
| **Credential protection** | systemd protects the server password. Bailey encrypts the signing key and supports offline recovery. |
| **Strict Sandboxing** | `ProtectSystem=strict` restricts writes. The service can update its logs and signing artifacts. |
| **Kernel Hardening**  | System calls are restricted (`SystemCallFilter`), and kernel tunables are locked to prevent elevation.  |
| **Network Isolation** | The app is restricted to local loopback and only permitted to bind to **UDP port 12002**.               |
| **Zero-Privilege**    | Runs as a dedicated `roughtime` user with no ability to gain new privileges (`NoNewPrivileges`).        |
| **Invisible Process** | The server cannot see other system processes or user home directories.                                  |

The [systemd unit](conf/roughtime.service) binds the JVM to `127.0.0.1:12002`.
Only nginx needs public listeners. On the Ed25519 host both ports use
the same backend and long-term public key.

## ❗ Security Trade-offs

While this system offers a robust security posture, we have simplified our standard internal deployment process in two ways to make this server easier to run.
You should be aware of these trade-offs.

### 1. Supply Chain Integrity (On-Host Builds)

This guide uses an **on-host build process**: the server pulls code via `git` and builds the artifact locally using Clojure.

* **Our Internal Standard:** We build artifacts offline in a secure environment, sign the Uberjar with a GPG key, and deploy to a private S3 bucket.
The host verifies the signature before starting the application, guaranteeing strict supply chain integrity.
* **The Trade-off:** We chose the `git` method for this public release to simplify the setup for new users.
This means you rely on the security of your GitHub connection and the integrity of the checkout rather than a cryptographic signature on the artifact itself.
It also means the host server is capable of modifying the application.

### 2. Key Isolation (Memory Hygiene)

The RoughTime protocol relies on a **long-term private key** to mint weekly delegation certificates.
Ideally, this key should never be loaded into the memory of a network-facing process.

* **The Risk:** This implementation decrypts and loads private key into the main server process.
  Because `java.security.PrivateKey` objects are immutable, they cannot be explicitly zeroed out in memory.
  They remain on the heap until garbage collected, theoretically exposing them to a memory-dump attack if the process were compromised.
* **The Ideal Design:** A more secure design would run rotations in a separate, one-shot `systemd` unit isolated from the network.
  The main server would never touch the long-term key, only receiving the short-term delegation certificates.
* **The Trade-off:** We combined these functions into a single service to avoid the complexity of maintaining multiple codebases and coordinated service units.

**Why this is reasonable:**
We believe this trade-off is acceptable for a public node because:

1. **Hardening:** The strict `systemd` sandbox and `NoNewPrivileges` flag make a memory-dump attack unlikely.
2. **Network Isolation:** Even if a key were accessed, the `IPAddressDeny=any` directive makes exfiltration difficult.
3. **Ecosystem Health:** The best protection against a leaked key is **server diversity**.
By simplifying the deployment, we encourage more independent nodes to join the network, which improves the security of the RoughTime ecosystem as a whole.

## 1. Initial Server Setup

Log into your remote server and ensure make is installed.

```bash
sudo dnf install -y make git
```

```bash
git clone https://github.com/Sturdy-Statistics/roughtime-server.git
```

Run the server commands below from `~/roughtime-server`.

The setup target installs Java, the Clojure CLI and nginx.
It will also create an unprivileged user to run the server and create some necessary directories.

```bash
make -f bootstrap.mk setup
```

## 2. Configure Nginx (UDP Proxy)

**Ed25519 only.** For the separate experimental host, use the
[P-384 proxy instructions](#p-384-udp-proxy).

The [stream configuration](conf/nginx-roughtime.conf) uses two IPv4
[UDP listeners](https://nginx.org/en/docs/stream/ngx_stream_core_module.html#listen)
and one upstream. The server selects the wire version from each request.
Either listener can carry any version the deployed JAR supports.

| Public UDP port | Clients | Private UDP upstream |
| --- | --- | --- |
| 2002 | Existing Google and draft clients | `127.0.0.1:12002` |
| 5319 | [RFC 10049 v1](https://www.rfc-editor.org/rfc/rfc10049.html#section-12.1) clients | `127.0.0.1:12002` |

### Set up a new proxy

Step 1 installs `nginx` and `nginx-mod-stream`. In `/etc/nginx/nginx.conf`,
place this block outside `http {}`. If a top-level `stream {}` block already
exists, add the include there once.

```nginx
stream {
    include /etc/nginx/stream.conf.d/*.conf;
}
```

```bash
make -f bootstrap.mk nginx-config
```

This installs `00-json_stream_log.conf` and `roughtime_serve.conf` in
`/etc/nginx/stream.conf.d/`. Continue with [validation](#validate-and-activate).

### Upgrade an existing proxy

`make -f server.mk deploy` leaves nginx untouched. First run the
[backend check on port 12002](#test-on-the-server). Check that UDP 5319 is free
and keep its ingress closed during setup. Review the installed file for
local changes. The commands below assume the standard paths and an unchanged
[JSON log format](conf/json_stream.conf).

```bash
sudo ss -lunp 'sport = :5319'
snippet=/etc/nginx/stream.conf.d/roughtime_serve.conf
sudo diff -u "$snippet" conf/nginx-roughtime.conf
```

If the only functional change is the new listener, save the previous file
outside the include glob and install the updated snippet. Record the backup
path for [rollback](#roll-back-the-nginx-listener).

```bash
backup=$(sudo mktemp -d /etc/nginx/roughtime-backup.XXXXXXXX) &&
  sudo cp -p "$snippet" "$backup/" &&
  echo "$backup" &&
  sudo install -m 0644 conf/nginx-roughtime.conf "$snippet"
```

For a customized installation, back up the active file and add
`listen 5319 udp reuseport;` beside the existing UDP 2002 listener in the
same `server` block. Keep a single copy of the upstream and server definitions.

### Validate and activate

Use [`nginx -T`](https://nginx.org/en/docs/switches.html) to check the
configuration on disk. A valid but empty `stream` block can pass a syntax
check. Confirm that both files appear, both `listen` lines specify UDP,
and the upstream is `127.0.0.1:12002`.

```bash
sudo nginx -T | grep -E 'stream\.conf\.d/(00-json_stream_log|roughtime_serve)\.conf|listen (2002|5319) udp|server 127\.0\.0\.1:12002|proxy_pass roughtime_udp_backend'
```

After successful validation, run `make -f bootstrap.mk nginx-enable` on
a new host to enable and start nginx. If nginx was already running, run
`make -f bootstrap.mk nginx-test` to test and reload. Check the live sockets.

```bash
sudo ss -lunp '( sport = :2002 or sport = :5319 or sport = :12002 )'
```

Expect nginx on both public ports. Once the service starts in step 5, Java
should appear only on `127.0.0.1:12002`. Leave the unit's bind restrictions
in place.

## 3. Firewall Configuration

For P-384 follow the [single-port checks](#verify-p-384-on-port-5319).
The following rules apply to the Ed25519 host.

Use separate inbound **Custom UDP** rules in the EC2 security group and
mirror them in any host firewall. Check [all security groups attached to
the instance](https://docs.aws.amazon.com/vpc/latest/userguide/security-group-rules.html)
for broader rules. Never open the range 2002–5319. Roughtime needs no TCP
rule. Keep 12002 private.

- **UDP 2002** — Preserve access for existing clients.
- **UDP 5319** — Leave ingress closed with protocol 0.3.0. Add this rule
  only after the candidate JAR passes 12/12 probes and the
  [local v1 checks](#test-on-the-server) pass on 12002 and 5319.

Limit each new rule to the test client's public IPv4 address (`/32`).
After [signed checks from another machine](#test-from-another-machine)
pass on that port, expand access to the intended clients and repeat the checks.

## 4. Provision credentials on a new server

**Restoring an existing server?** Skip this section and follow [Recover a signing identity](RECOVERY.md).
The published Roughtime public key must stay the same across machines.

Run this once in a trusted terminal where session output is private. The
command deliberately prints the randomly generated 32-byte server password
in Base64 for easy storage in a password manager. Anyone with a transcript
has a copy of that password. The admin backup password you enter at the
prompt protects a separate offline recovery key.

```bash
make -f bootstrap.mk secrets
```

Provisioning requires a fresh temporary directory and refuses existing
credentials, backup keys or signing artifacts. If interrupted, inspect and
preserve the files before deciding how to resume. `FORCE=1` cannot turn a
partial installation into a new one.

The target encrypts the server password with `systemd-creds`, decrypts the
result and compares the original bytes before installing
`/etc/roughtime/password.bytes.cred`. The service receives the plaintext
password from systemd at startup. The recipe specifies PCRs 0 and 2 and
leaves [systemd's key selection](https://man7.org/linux/man-pages/man1/systemd-creds.1.html)
on automatic. If hardware binding is required, verify that the installed
credential is bound to the host's TPM.

### Save the recovery material

Save these files in secure offline storage **before cleanup**. Preserve the
filenames. Keep the admin password separately.

| File | Purpose |
|---|---|
| `/dev/shm/roughtime-secrets/password.bytes` | Unlocks the server keychain. The displayed Base64 value encodes exactly these bytes. |
| `/dev/shm/roughtime-secrets/OFFLINE_backup_keychain.enc` | With the admin password, unlocks the server keychain if the server password is lost. |
| `resources/tempel_server_keys/backup_pub.key` | Public half of the recovery keypair. Every server JAR must contain this original resource. Git ignores it. |

```bash
make -f bootstrap.mk clean-secrets
```

This removes known temporary files in the default staging directory. The
checkout retains the public resource. **Complete the backup after initial
deployment** by saving the three signing artifacts below. Neither recovery
method can reconstruct a lost signing key or a lost Bailey keychain.

## 5. Deploy and Manage the Service

The deployment process uses a dedicated system user (`roughtime`) and a release-management directory structure to keep your production environment clean.

### Check compatibility before deployment

On your development machine, run `make -f server.mk predeploy` on the revision you intend to ship.
It checks each enabled wire version with an independent Go client against a temporary loopback server.
For an existing local server or a specific JAR, see the [pre-deploy check](README.md#pre-deploy-interoperability-check).
This is a separate check. The deployment targets still pull and build on the host and do not run it automatically.

### Initial Deploy

For P-384, use the [separate procedure](#p-384-service-selection) above.
On a **new Ed25519 server only**, complete [credential setup](#4-provision-credentials-on-a-new-server)
and save the recovery material first. The old `make -f server.mk server`
shortcut now stops with instructions. The commands below stage the JAR,
create the signing identity once under the service account and enable
the service only if both steps succeed.

```bash
make -f server.mk install-jar &&
sudo systemd-run --wait --collect --pipe \
  -p User=roughtime -p Group=roughtime -p WorkingDirectory=/opt/roughtime \
  -p UMask=0077 \
  -p LoadCredentialEncrypted=password.bytes:/etc/roughtime/password.bytes.cred \
  /bin/sh -c 'exec /usr/bin/java -jar /opt/roughtime/current-standalone.jar --provision-identity --tpm-secrets-dir "$CREDENTIALS_DIRECTORY"' &&
make -f server.mk server-enable
```

Record the printed Base64 Roughtime public key independently of this backup.
This is the value clients trust. Save these three files from
`/opt/roughtime/artifacts` together in addition to the material from step 4.

| File | Purpose |
|---|---|
| `bailey-keychain.encrypted` | Encrypted server keychain containing the key that decrypts the signing key. |
| `longterm.prv.bytes` | Encrypted long-term Roughtime signing key. |
| `longterm.pub` | Matching Roughtime public identity checked at startup. |

Refresh the backup after Bailey key rotation or a password change. Weekly
online certificates are disposable. The service mints a new one on startup.

Provisioning refuses existing identity files, including partial sets. Never
put `--provision-identity` in the service unit or run it to repair a server.
If files are missing, stop the service and follow the [recovery instructions](RECOVERY.md).

### Subsequent Updates

Deploy the new JAR first. Keep the UDP 2002 rule and check signed replies
before and after the service restart. To add UDP 5319, follow the
[proxy upgrade](#upgrade-an-existing-proxy) and [firewall steps](#3-firewall-configuration)
separately. No new keys, second JVM or systemd changes are needed.

```bash
make -f server.mk deploy
```

This pulls the latest code, builds a new Uberjar and updates the
`current-standalone.jar` symlink. It installs the service unit if needed,
restarts the service and tails the logs. Expect a brief interruption while
the JVM restarts.

> **Note:** these commands tail the server logs.
> Press `Ctrl-C` to exit `journalctl`. The server keeps running.
> (You can stop the server using the `server-stop` target.)

## 6. Test the Server

Set `EXPECTED_PUBKEY` on each test machine to the Base64 Ed25519 public
key recorded independently for this server. Use the same key for all
checks. For a 0.3.0 installation, run only the Google and typed draft
checks and omit `v1` from the backend probe.

### Test on the server

With the [Go probe prerequisites](README.md#pre-deploy-interoperability-check),
run the first command to check
the backend. Run the other two after activating the nginx listeners.

```bash
make -f server.mk predeploy-running RT_PUBKEY="$EXPECTED_PUBKEY" RT_PORT=12002 RT_VERSIONS="Google draft-12 v1"
make -f server.mk predeploy-running RT_PUBKEY="$EXPECTED_PUBKEY" RT_PORT=2002 RT_VERSIONS="Google draft-12"
make -f server.mk predeploy-running RT_PUBKEY="$EXPECTED_PUBKEY" RT_PORT=5319 RT_VERSIONS=v1
```

Expect 3/3, 2/2 and 1/1 passes respectively. The Go tool calls the typed
draft wire ID `draft-12`. The probe requires the typed format used by
drafts 14–19. These loopback checks bypass the external firewall.

### Test from another machine

From the [client checkout](https://github.com/Sturdy-Statistics/roughtime-client#rfc-v1-and-typed-drafts),
set `HOST` to the server's public IPv4 address.

```bash
clojure -M:run --address "${HOST}:2002" --public-key "$EXPECTED_PUBKEY" --version-no 0
clojure -M:run --address "${HOST}:2002" --public-key "$EXPECTED_PUBKEY" --version-no 0x8000000c
clojure -M:run --address "${HOST}:5319" --public-key "$EXPECTED_PUBKEY" --version-no 1
```

Require `:response-version` **0**, **2147483660** and **1**, respectively,
with `:radi-micros 10000000` and clock skew within that radius. A signed
fallback can exit successfully. Only **1** on UDP 5319 verifies the RFC path.

If the direct check passes but the proxy checks fail, inspect the listeners
and `/var/log/nginx/roughtime-udp.error.log`. After the five-second log
flush, look in `/var/log/nginx/roughtime-udp.access.log` for each
`server_port` and the same `upstream_addr` of `127.0.0.1:12002`. If only
the external tests fail, check the public address and ingress rules.

## 7. Rollbacks

### Roll back the nginx listener

If adding 5319 fails, withdraw the new UDP 5319 ingress rule and keep
2002 open. Restore the previous snippet using the backup directory recorded
during the upgrade. For a custom setup, restore the corresponding active file.

```bash
sudo install -m 0644 "${backup:?set backup to the saved directory}/roughtime_serve.conf" \
  /etc/nginx/stream.conf.d/roughtime_serve.conf &&
  make -f bootstrap.mk nginx-test
```

Check the [live sockets](#validate-and-activate) and repeat both external
UDP 2002 checks with the original key. The JAR rollback commands below
leave nginx and firewall rules untouched. Withdraw 5319 before reverting
to a release without v1 support.

Sturdy Statistics keeps the last 5 JAR releases by default.

### List Available Releases

See what versions are currently archived on the server:

```bash
make -f server.mk releases
```

### Quick Rollback

To immediately revert to the version used *just before* the current one:

```
make -f server.mk rollback
```

### Rollback to a Specific Version

If you need to go further back (e.g., the 3rd newest version):

```
make -f server.mk rollback-n N=3
```

To "undo" a rollback, reset to the newest:

```
make -f server.mk rollback-n N=1
```

## 8. Maintenance & Logs

Follow [Update Amazon Linux 2023 and Java](OS_UPDATE.md) to patch an existing
server while keeping the deployed JAR and signing identity in place.

Standard `systemd` commands are wrapped for convenience:

* View Status: `make -f server.mk server-status`

* Tail Logs: `make -f server.mk server-logs`

## 9. after changing the unit definition `roughtime.service`

If you choose to modify the service definition file, you must re-install it and restart the service as follows:

```
make -f server.mk server-install
make -f server.mk server-restart
```

<!-- Local Variables: -->
<!-- fill-column: 100000 -->
<!-- End: -->

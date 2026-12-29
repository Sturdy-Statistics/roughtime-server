# RoughTime UDP Server (Clojure)

This repository implements a RoughTime server in Clojure.

The server uses the [Sturdy Statistics Roughtime protocol library](https://github.com/Sturdy-Statistics/roughtime-protocol#protocol-support).
The server itself is built using `core.async` to batch responses.

**IETF drafts 01 and 02 have partial support.** The server answers these drafts
only when a request is alone in its batch. See [Batching](#3-batching) for the drop policy.

**Untyped drafts 12 and 13 are unsupported.** Drafts 12–19 share the wire ID
`0x8000000c`. A request without `TYPE` could be an older request or a malformed
request from a newer client. The server follows the [draft 14 rule](https://www.ietf.org/archive/id/draft-ietf-ntp-roughtime-14.html#section-5.1)
for this ID, requiring `TYPE=0` in requests and sending `TYPE=1` in replies.

## Architecture Overview

The server is structured as a linear pipeline:

```
UDP socket
   ↓
request-channel (sliding-buffer)
   ↓
batcher
   ↓
batch-channel
   ↓
workers (pipeline-blocking)
   ↓
response-channel
   ↓
sender
   ↓
UDP socket
```

Each stage has a single responsibility:

| Stage      | Responsibility                               |
|------------|----------------------------------------------|
| UDP server | Read incoming datagrams and enqueue requests |
| Batcher    | Form batches to amortize crypto cost         |
| Workers    | Generate RoughTime responses (CPU-bound)     |
| Sender     | Send responses back via UDP                  |

The main thread supervises all four stages. See [Pipeline supervision](#5-pipeline-supervision)
for the failure and restart policy.

## Quick Start

The Clojure CLI downloads [roughtime-protocol 0.5.0](https://clojars.org/com.sturdystats/roughtime-protocol/versions/0.5.0)
from Clojars. These commands use the default Ed25519 identity.
For [experimental P-384](#experimental-p-384-identity), provision a separate identity.

### 1. Provision a fresh development checkout

Use a POSIX shell, a JDK and the Clojure CLI. Run these commands from the
`roughtime-server` repository root in an interactive terminal. This creates
a disposable local identity and requires no systemd or TPM. For production,
follow [DEPLOY.md](DEPLOY.md#4-provision-credentials-on-a-new-server).

```bash
mkdir -p logs resources/tempel_server_keys &&
mkdir -m 700 secrets artifacts &&
  (umask 077 && head -c 32 /dev/urandom > secrets/password.bytes &&
   chmod 400 secrets/password.bytes) &&
  clojure -X:make-backup-key &&
  clojure -M:run --provision-identity
```

Enter an admin backup password when prompted. The provisioning command
prints the public identity and exits. Save the admin password and move
`secrets/OFFLINE_backup_keychain.enc` to secure offline storage. Leave
`resources/tempel_server_keys/backup_pub.key` in the checkout.

### 2. Start the server

Run this on the first start and every subsequent start.

```bash
clojure -M:run
```

The server listens on `127.0.0.1:2002`. Copy the `:b64` value from
`artifacts/longterm.pub` or the server's public key log entry.

Run `clojure -M:run --help` to list the options without loading keys.
Use `--port 12002` or the systemd unit's `:port 12002` syntax. Ports range
from 1 to 65535. Unknown options, extra arguments and invalid values exit
with status 1 before the server opens logs or checks credentials. Omit
`--provision-identity` on normal starts. Values like `no` and `0` are invalid.

### 3. Verify a signed reply

In a second terminal on the **same machine**, change to the root of the
[client checkout](https://github.com/Sturdy-Statistics/roughtime-client).
Both repositories have a `:run` alias. Run the following command from
`roughtime-client` with the Roughtime public key from step 2.

```bash
clojure -M:run --address 127.0.0.1:2002 --protocol udp \
  --public-key "<YOUR-KEY-B64>" --version-no 0x8000000c
```

A verified response includes `:midp` and `:skew`. Stop the server with
Ctrl-C. To check interoperability without provisioning a local identity,
see the [temporary Go client check](#pre-deploy-interoperability-check).

### Experimental P-384 identity

For a dedicated systemd host, follow the [P-384 service instructions](DEPLOY.md#p-384-service-selection).
The commands here use a local development checkout.

Each server uses one signing identity. The default `--key-type ed25519`
also accepts existing Ed25519 files without a type field. Choose P-384
in a fresh checkout with its own credentials and backup key. Follow
[step 1](#1-provision-a-fresh-development-checkout) through
`clojure -X:make-backup-key`, replacing the final provisioning command
with the first command below. Move the offline backup to secure storage
as in step 1.

```bash
# Once, on a fresh installation
clojure -M:run --key-type ecdsa-p384 --provision-identity

# Every start
clojure -M:run --key-type ecdsa-p384 --port 5319
```

The P-384 public file records `:public-key-type "ecdsa-p384"` and the
52-byte padded key in Base64 and hex. Startup checks the selected type,
the delegation and the server selector. Changing the flag cannot convert
an existing identity. Keep the original key and backups for each host.

From the P-384 client checkout, set `P384_KEY` to the original `:b64`
value and verify the signed version is `2147484548`.

```bash
clojure -M:run --address 127.0.0.1:5319 --public-key "$P384_KEY" --version-no 0x80000384
```

### Check RFC v1 and typed drafts locally

For the optional UDP test, check out the [client](https://github.com/Sturdy-Statistics/roughtime-client)
at `../roughtime-client` with the same protocol. Run `clojure -X:test:loopback`
from that client checkout to check signed IPv4 and IPv6 exchanges using
disposable keys and ephemeral ports.

For a manual check with the identity from step 1, start the server with
`clojure -M:run --port 5319` from this repository.
In the client checkout set `KEY` to the Base64 public key from step 2.

```bash
clojure -M:run --address 127.0.0.1:5319 --public-key "$KEY" --version-no 1
clojure -M:run --address 127.0.0.1:5319 --public-key "$KEY" --version-no 0x8000000c
```

Expect `:response-version` to be `1` and `2147483660`, respectively. The
server selects the version from each packet on the same UDP listener.
[RFC 10049 assigns UDP 5319](https://www.rfc-editor.org/rfc/rfc10049.html#section-12.1).
This command starts one listener on port 5319. The default port is 2002.
For both ports on one host, see the [nginx deployment](#deployment-notes).

### Troubleshooting startup

| Missing input | What to check |
|---|---|
| Backup public key | Bailey loads `tempel_server_keys/backup_pub.key` from the classpath. Restore the original file under `resources/` and rebuild if running a JAR. The offline private backup stays offline. |
| Server credential | The default is `secrets/password.bytes`. Check `--tpm-secrets-dir` if configured. New setups require 32 binary bytes and file mode `0400`. |

For an existing identity, follow [recovery](RECOVERY.md) before restarting.
Generating fresh keys or a random password cannot restore that identity.

## Provisioning and recovery

For a first deployment follow [credential setup](DEPLOY.md#4-provision-credentials-on-a-new-server)
and [initial deployment](DEPLOY.md#initial-deploy). Setup deliberately displays
the server password once. Use a private terminal.

To keep an existing public identity, [restore from backup](RECOVERY.md)
using the saved server password or the offline recovery key. Run this drill
from the server checkout to test both paths with disposable material.

```sh
clojure -M:recovery-test
```

The drill provisions separate P-384 and Ed25519 identities. For each one
it checks that startup exits 1 when the backup public key or the credential
is missing, one at a time. It deletes the source files and restores into
fresh JVMs, first with the saved password and then, after deleting that
password, with the offline key. On the original and both restored servers,
it verifies UDP replies against the original public key before and after
online key renewal. It uses real Bailey encryption and loopback UDP, and
simulates systemd's credential file. No TPM, root access or production keys
are needed. The regular test suite checks the Make recipes with simulated
privileged commands.

## Pre-deploy interoperability check

Run this on your development machine from the server repository before deploying.

```sh
make -f server.mk predeploy
```

The target runs the UDP pipeline on an OS-assigned port on `127.0.0.1`, with a fresh in-memory signing identity.
It uses the protocol dependency in `deps.edn` and stops the temporary server even if a probe fails.
It skips Bailey, TPM provisioning, key rotation and nginx. It leaves your running service and deployment files alone.

You need Make, the Clojure CLI and Go. The first run builds [Tanner Ryan's roughtime-debug v1.28.5](https://github.com/tannerryan/roughtime/tree/v1.28.5/cmd/roughtime-debug) under `target/interop/`.
The [pinned module](https://github.com/tannerryan/roughtime/blob/v1.28.5/go.mod) requires Go 1.27.5 or newer. Go can download the toolchain automatically if enabled.
Building may require network access. All Roughtime probes stay on IPv4 loopback.

### Testing a specific build

The build clears `target/` and writes one standalone JAR.

```sh
clojure -T:build uber &&
  jar="$(ls target/roughtime-server-*-standalone.jar)" &&
  make -f server.mk predeploy RT_JAR="$jar"
```

### Checking an already running server

```sh
# Defaults to 127.0.0.1:2002 and the :b64 field in artifacts/longterm.pub.
make -f server.mk predeploy-running

# Alternatively, pass the local server's port and base64 public key.
make -f server.mk predeploy-running RT_PORT=12002 RT_PUBKEY="$LOCAL_PUBLIC_KEY"
```

This target only runs the client. It never starts or stops the server.

### Interpreting results

The unfiltered release check requires **12 of 12** probes, even if a stale
JAR advertises fewer versions. Each probe invokes the Go client with `-ver`.
Google and draft probes use `-flex`. The strict `-ver v1` probe rejects
draft signature contexts.
A broad scan alone can succeed with just one verified response.
Each selected version must authenticate, respect the UDP size limit, report the server's expected ten-second radius, and include the client's local receive time in the signed interval.
The Go client calls `0x8000000c` `draft-12`. Only the typed probe for drafts 14–19 counts as a pass. An untyped fallback counts as a failure.
Any failed version makes the command exit nonzero. The Go client may retry with a different padding size, so a pass covers at least one request size per version.
The probes run sequentially, including drafts 01 and 02. A pass for either
draft covers a single request. The [offline worker test](test/roughtime_server/worker_test.clj)
checks mixed batches and reply destinations.

For diagnosis, restrict the versions or show the Go client's full output. A subset only reports on the selected versions.

```sh
make -f server.mk predeploy RT_VERSIONS="draft-08 draft-12"
make -f server.mk predeploy-running RT_VERSIONS="draft-02" RT_VERBOSE=1
```

Run `clojure -X:test` for the offline tests. They do not require Go or a running server.

### Experimental P-384 loopback with Roughenough

The [opt-in test](roughenough/roughtime_server/roughenough_test.clj) runs the
Rust client against this server's UDP pipeline. It binds to `127.0.0.1` on
an OS-assigned port, generates a disposable P-384 identity in memory and
stops the pipeline afterward. It skips provisioning, stored keys and rotation.
The server defaults to Ed25519 and the Go check covers its 12 versions.

From the server checkout, build the [pinned Rust client](https://github.com/int08h/roughenough/tree/aa28f53a3ce0df7f975a1d612d991ea480a35abd)
with Rust 1.94.1 and Cargo. Skip the clone if that checkout already exists.

```sh
git clone https://github.com/int08h/roughenough.git ../roughenough
git -C ../roughenough checkout --detach aa28f53a3ce0df7f975a1d612d991ea480a35abd
(cd ../roughenough && cargo build --locked -p roughenough-client --bin roughenough_client)

ROUGHENOUGH_CLIENT="$PWD/../roughenough/target/debug/roughenough_client" \
  clojure -X:test:roughenough
```

The client must authenticate the time and 10-second radius with the
correct public key, time out with a different valid key, then succeed
again with the original key. The wrong key changes the request's `SRV`
selector, so the server drops that request.

## Design Principles

### 1. Queue capacities

| Option | Default | Unit | Capacity at 256 requests per batch |
| --- | ---: | --- | ---: |
| `request-queue-depth` | 16,384 | Incoming datagrams | 16,384 requests |
| `batch-queue-depth` | 128 | Batches awaiting workers | 32,768 requests |
| `response-queue-depth` | 64 | Batches awaiting the sender | Up to 16,384 replies |
| `stats-queue-depth` | 1,024 | Timing samples | 1,024 samples |

Both batch queues scale with `max-batch-size`. For example, doubling the
batch size doubles the number of packets they can hold. If you previously
set `response-queue-depth` to 16,384 explicitly, remove that override to
use the smaller default.

Workers release the original datagrams after generating replies. The sender
uses each request's length to reject replies larger than the request.
With 1 KiB requests and 768-byte replies, the three packet queues at capacity
hold about 60 MiB of payloads (16 + 32 + 12 MiB). Budget additional memory
for JVM objects, work in progress and signing. The kernel's socket buffers
are separate from the JVM heap.

### 2. Drop at the Edge

When overloaded:

- The request channel may drop requests (using `sliding-buffer`), and
- The kernel socket buffer may drop packets

The receiver counts each eviction from the sliding buffer as
`:overload-dropped`. With core.async 1.8.741 the channel runs its transducer
under the channel lock immediately before inserting the new item. At that
point a full buffer means exactly one eviction. Checking before the put
would race the batcher. When upgrading core.async, recheck this assumption
and run the [receiver tests](test/roughtime_server/receiver_test.clj).
Datagrams lost before the application reads them are outside these counts.

#### Request size limits

`--min-msg-size` and `--max-msg-size` count message bytes, excluding the
12-byte IETF header. Google sends a bare message. Both formats require at
least 1,024 bytes in the UDP payload. With the defaults, the server accepts
the following sizes.

| Format | Message bytes | UDP payload bytes |
| --- | ---: | ---: |
| Google | 1,024–2,048 | 1,024–2,048 |
| IETF | 1,012–2,048 | 1,024–2,060 |

Both limits must be multiples of four between 1,012 and 4,080 inclusive.
The minimum can equal the maximum. The largest permitted IETF packet is
4,092 bytes, leaving four bytes free in the fixed 4,096-byte receive buffer.
The receiver drops full buffers because the datagram may have been truncated.
It checks sizes before copying requests into the queue. Invalid size settings
stop startup with exit status 1.

### 3. Batching

RoughTime responses have a large fixed cost (~30 μs) and a small per-request cost (~4 μs).

The batcher waits without a timer until it takes the first datagram from the
request queue. That datagram starts a single `flush-ms` interval (default
100 ms). Later arrivals do not extend it. The batcher flushes when the
interval expires, the batch reaches `max-batch-size` (default 256), or the
input closes, whichever comes first. Two requests arriving within that
interval can share a batch even under light load.

`--max-batch-size` accepts 1 to 1,024 requests. The server rejects larger
values at startup. At 1,024 Google requests, each reply takes 1,000 bytes.
One more request would add a 64-byte proof level and exceed the 1,024-byte
minimum request size. The sender still checks each reply against its request.

**Drafts 01 and 02 are single-request only.** Each distinct nonce would require
a separate signature. When the batch contains two or more datagrams, the
server silently drops any request negotiated as draft 01 or 02. This applies
even when only one request in the batch selects that draft.

For example, a batch of drafts `[01 08 02 08]` produces two draft-08 replies
with one shared signature, each sent to its original requester. A batch of
`[01 02]` produces no replies.

#### Single-identity requests

The server uses one long-term public key. It checks the cached
[`SRV` identifier](https://datatracker.ietf.org/doc/html/draft-ietf-ntp-roughtime-15#section-5.2)
against `longterm.pub` at startup and every certificate renewal. Rotating
the online key leaves the identifier unchanged.

From draft 10 onward, the server answers requests with a matching or
absent `SRV`. It silently drops unknown or malformed selectors before
building the Merkle tree or signing. The other requests in the batch
retain their original destinations. Earlier drafts ignore `SRV`.

The protocol parses each request once and returns a reply slot for each
destination, plus counts of rejections and response failures. A missing
delegation or an out-of-window midpoint affects only eligible requests
for that version. Workers check the same certificate before and after
processing. If it expires during processing, they discard the whole
batch and count each request once as a response failure.

### 4. CPU Isolation

CPU-intensive work runs in a dedicated worker pool using:

```clj
core.async/pipeline-blocking
```

The commandline arg `num-workers` allows you to customize the number of workers in the pool.

### 5. Pipeline supervision

If the receiver, batcher, worker pipeline or sender exits unexpectedly, the
server names the first failed stage on standard error, logs a fatal event
with the cause when available, and exits with status 1. The same policy
applies to unexpected exceptions inside the worker pool. The
[systemd unit](conf/roughtime.service) sets `Restart=on-failure` and
`RestartSec=2`. Check `journalctl -u roughtime` for the failure and restart.

Malformed requests and recoverable UDP send errors affect individual replies.
A missing delegation or a midpoint outside the signing window counts as a
response failure for the affected version. Other versions in the batch can
still succeed while the active certificate remains valid. Unexpected errors
during response generation reach the supervisor with their original cause.
A stalled or stopped stats collector can lose samples without restarting the
service. Supervision detects exits and exceptions, so a stage that stays
alive while blocked will not trigger a restart.

### 6. Graceful shutdown

On a requested stop, the server closes the request queue to new arrivals.
The batcher processes queued requests and flushes the final partial batch
without waiting for `--flush-ms`. Workers finish signing while the sender
uses the original UDP socket to deliver the remaining replies.

The pipeline has **200 ms total** to drain. When the sender finishes or the
deadline passes, the server closes the socket to wake the receiver. If time
runs out, the server logs a warning and abandons unsent replies. It waits
up to another 200 ms for the receiver to exit.

## Performance Notes

### Reading server statistics

Look for `:roughtime-server/stats` in the structured logs. The collector
reports every minute, including when no sends succeed. It also reports
after 100,000 timing samples without resetting the minute timer. On shutdown
it drains pending samples and attempts one final report. Shutdown does not
wait for the collector, so this last log entry is best effort.

The `:counters` map contains totals since this server started. Subtract
successive snapshots to measure activity over an interval.

| Counter | What increments it |
| --- | --- |
| `:received` | A datagram read from the UDP socket, before size checks |
| `:invalid-size` | A size violation or a possibly truncated datagram |
| `:overload-dropped` | An older request displaced from the full request queue |
| `:rejected` | An invalid request, an unmatched identity, draft 01/02 in a batch, or a request received after intake closed |
| `:response-failed` | A request affected by a response generation error, invalid signing window or oversized reply |
| `:send-failed` | A UDP send that returned zero or raised a socket or destination error |
| `:sent` | A reply accepted by the local UDP socket. Delivery to the client is unconfirmed. |
| `:stats-dropped` | A lost timing sample for an already counted send |

Counters update independently. Work in progress, a forced shutdown or a
stage failure can leave a gap between received datagrams and outcomes.
Do not infer overload from this gap. Use `:overload-dropped` directly.

### Timing samples

Each report includes its `:trigger` (`:interval`, `:sample-limit` or
`:shutdown`), the number of samples since the previous report in `:samples`,
and their averages in `:mean-ns`. With no samples the averages map is empty.

The sender measures elapsed time in nanoseconds for each reply accepted by
the UDP socket. `:total` runs from the return of the receive call through
the end of that reply's send call. It excludes network transit.

| Field | What it measures |
| --- | --- |
| `:receive-and-queue` | Checking and copying a datagram before enqueueing it |
| `:rcv-queue` | Time until the batcher takes this request |
| `:batch-wait` | Time from joining a batch until the batch is ready |
| `:worker-queue` | Time until a worker starts the batch |
| `:respond` | Elapsed worker processing time divided by the number of inputs |
| `:snd-queue` | Time from response generation until this send starts, including earlier sends in the batch |
| `:send` | Duration of this send |

Only `:respond` divides the elapsed time by batch size. Each request waits
for the whole batch to finish, so use the measured `:total` for latency.
None of these wall-clock measurements directly measures CPU usage.

In an earlier test on an M2 MacBook Air, load shedding started above about
20,000 requests/sec. At 25,000 requests/sec the observed `:respond` averaged
11.8 µs per input with two workers and batches of 512, and 10.6 µs with
one worker and batches of 64. The old `:batch` field divided waiting time
by batch size. Including that value in a CPU cost estimate overstated the
work done by the batcher.

### Load Shedding & Back-pressure

When the sender falls behind, the response queue fills and blocks workers.
The batch queue then fills and blocks the batcher. Once the sliding request
queue fills, each new datagram replaces the oldest request still waiting
there. This preserves completed work and favors recent arrivals when the
sender catches up.

If a UDP send fails for one destination, the sender skips that reply without
retrying and continues with the rest of the batch. It logs at most one warning
per second for these errors.

Only replies accepted by the socket produce timing samples. The sender offers
them to a separate queue (`stats-queue-depth`, default 1,024). If the queue is
full or closed, the sender drops the new sample and continues sending replies.

---

## Running the Server

### Running the server directly

To run the server from source:

```bash
clojure -M:run
```

Startup and renewal require the existing signing identity. If any file goes
missing, restore the original files from backup. See [Quick Start](#quick-start)
for a new development identity and [DEPLOY.md](DEPLOY.md) for production.

For both key types the online certificate lasts eight days. The server renews
it every Wednesday at 1 a.m. Pacific time. A renewal must preserve the
long-term public key's `SRV` selector, even if both identity files have
changed on disk. If renewal fails, the server logs the remaining lifetime
and the error, keeps the current certificate and retries once an hour. After a
successful retry it resumes the regular Wednesday schedule.

If the certificate expires, the server logs `certificate-expired` and exits
with status 1, even if no requests arrive or renewal is blocked. A clock step
back before the certificate's start time also stops the service. The supplied
systemd unit restarts it on failure. If the signing identity is missing, restore
it before restarting the service. Never run provisioning to repair a lost key.

### Verifying operation

The standalone server defaults to `127.0.0.1:2002`. Use the
[running-server check](#checking-an-already-running-server) to verify a
signed response. The systemd deployment uses a different loopback port.

### Deployment notes

The [EC2 deployment guide](DEPLOY.md) covers a mostly automated setup.
For routine maintenance, follow [Update Amazon Linux 2023 and Java](OS_UPDATE.md).

- [Provisioning](DEPLOY.md#4-provision-credentials-on-a-new-server) encrypts the server password with `systemd-creds` using automatic key selection.
- The [systemd service](conf/roughtime.service) listens only on `127.0.0.1:12002`.
- On the Ed25519 host, [nginx](conf/nginx-roughtime.conf) forwards **UDP 2002**
  and **UDP 5319** to the same backend. Both ports use one public key.
- On the separate experimental P-384 host, use
  [`make -f bootstrap.mk nginx-config-p384`](DEPLOY.md#p-384-udp-proxy)
  for **UDP 5319 only**. Verify the signed version `0x80000384` with its own pin.

Servers running protocol 0.3.0 cannot sign RFC v1 replies. When upgrading, deploy
an RFC-capable JAR, [update nginx separately](DEPLOY.md#upgrade-an-existing-proxy)
and [verify both ports](DEPLOY.md#6-test-the-server) with the original key.

If you require hardware binding, verify that the installed credential is bound to the host's TPM.

## Future CLI work

The server uses `babashka.cli`. Evaluate whether `clojure.tools.cli` could
simplify argument parsing. Use the [configuration tests](test/roughtime_server/config_test.clj)
to check the [systemd unit's keyword arguments](conf/roughtime.service) and
ensure malformed options cannot trigger identity provisioning.

## License

Apache License 2.0

Copyright © Sturdy Statistics


<!-- Local Variables: -->
<!-- fill-column: 1000000 -->
<!-- End: -->

# Update Amazon Linux 2023 and Java

Use this checklist for an existing Roughtime server on EC2. A full OS update
includes available fixes for Amazon Corretto 25 and the system CA bundle.
For an urgent Java patch, you can update just those packages.

Plan for a brief interruption. Run the host commands in Bash, one block
at a time. Keep the deployed JAR and signing identity in place. Skip
`make -f server.mk deploy`, which pulls code and rebuilds the JAR.

## 1. Check the server and recovery material

Before maintenance, confirm you have the public key trusted by clients,
the [matching identity files](RECOVERY.md#1-prepare-the-inputs) and either
the saved server password or the offline recovery keychain and its admin
password. Keep the offline key off the server.

On the server, record the current versions and check both services.

```bash
cd ~/roughtime-server
rpm -q system-release ca-certificates
uname -r
rpm -qf "$(readlink -f /usr/bin/java)"
/usr/bin/java -version
systemctl is-active roughtime nginx
systemctl is-enabled roughtime nginx
sudo dnf check
make -f bootstrap.mk verify-secrets
```

Expect two `active` lines, two `enabled` lines, no package problems and
`Verify OK`. Resolve any problems before updating. The [service](conf/roughtime.service)
uses `/usr/bin/java`. Check that its RPM is `java-25-amazon-corretto-headless`.

`verify-secrets` checks whether systemd can decrypt the installed credential
on this boot. It cannot confirm TPM binding or validate a password saved
elsewhere. Leave a working credential alone.

## 2. Choose a release and preview the changes

Amazon Linux 2023 uses [versioned repositories](https://docs.aws.amazon.com/linux/al2023/ug/deterministic-upgrades-usage.html).
Check DNF directly if the login banner looks stale.

```bash
sudo dnf check-release-update
```

Enter the full release number from DNF at the prompt below. If DNF lists
no newer release, use the installed version from
`rpm -q --qf '%{VERSION}\n' system-release` to check for outstanding packages.
Keep the same Bash session through step 3.

```bash
read -r -p 'Target Amazon Linux release number? ' release
```

Choose **one** preview. DNF resolves the transaction and then declines it
because of [`--assumeno`](https://dnf.readthedocs.io/en/stable/command_ref.html).

**Full OS update, including Java**

```bash
sudo dnf upgrade --releasever="${release:?Set the target release}" --assumeno
```

**Corretto 25 and CA certificates only**

```bash
sudo dnf upgrade --releasever="${release:?Set the target release}" --assumeno \
  java-25-amazon-corretto-headless ca-certificates
```

Review the versions, kernel changes and removals. For a security fix,
compare the proposed packages with the [Amazon Linux advisories](https://alas.aws.amazon.com/).
`Operation aborted` after the summary is expected. Resolve any dependency
or repository errors first. If DNF reports nothing to do, check whether
an earlier update still needs a reboot or service restart before finishing.

## 3. Apply the reviewed update

Run **only the command matching your preview**. Check that the summary
still matches before confirming. If installed, [smart-restart](https://docs.aws.amazon.com/linux/al2023/ug/managing-repos-os-updates.html)
may restart services during the update.

**Full OS update, including Java**

```bash
sudo dnf upgrade --releasever="${release:?Set the target release}"
```

**Corretto 25 and CA certificates only**

```bash
sudo dnf upgrade --releasever="${release:?Set the target release}" \
  java-25-amazon-corretto-headless ca-certificates
```

**If DNF reports any failed packages, pause before rebooting.** Inspect
`sudo dnf history info last`, `/var/log/dnf.rpm.log` and `sudo dnf check`.
Some packages may already have changed. Resolve the errors, then preview
and finish the outstanding updates against the same release.

After a successful transaction, check the installed packages and credential.

```bash
sudo dnf check
rpm -q system-release kernel java-25-amazon-corretto-headless ca-certificates
/usr/bin/java -version
make -f bootstrap.mk verify-secrets
```

Confirm `dnf check` is clean and the versions match the preview. A targeted
Java update normally leaves `system-release` unchanged. If credential
verification fails, defer the restart and see [Credential recovery](#credential-recovery).

## 4. Activate the update

- **Full OS update.** Reboot during the maintenance window. A new kernel
  [takes effect on reboot](https://docs.aws.amazon.com/linux/al2023/ug/managing-repos-os-updates.html).
  Follow the [EC2 reboot instructions](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-instance-reboot.html).
  Select the instance in the EC2 console, choose **Instance state → Reboot
  instance** and reconnect when it comes back up.
- **Java update without a reboot.** Run `sudo systemctl restart roughtime`
  to load the new runtime and CA bundle. Running `java -version` alone
  leaves the existing JVM running.

## 5. Verify the running service

### On the server

```bash
cd ~/roughtime-server
uname -r
/usr/bin/java -version
make -f bootstrap.mk verify-secrets
systemctl is-active roughtime nginx
systemctl show roughtime -p ExecMainStartTimestamp -p NRestarts
timedatectl show -p NTPSynchronized
sudo journalctl -u roughtime -b -n 30 --no-pager
```

After a kernel update, match `uname -r` to the new kernel. Look for
`Verify OK`, two `active` lines and `NTPSynchronized=yes`. Allow time for
clock synchronization and JVM startup. Confirm Roughtime started after
the update and isn't restarting repeatedly. In the journal, look for a
new online certificate, the **original long-term public key** and
`started key rotators`. If startup fails, inspect the journal before
changing credentials.

### From a separate client machine

For the P-384 host, repeat the [UDP 5319 check](DEPLOY.md#verify-p-384-on-port-5319)
with the original P-384 pin. Require `:response-version 2147484548` and
skip the Ed25519 checks below.

For a server offering RFC v1, repeat the
[external checks on UDP 2002 and 5319](DEPLOY.md#test-from-another-machine)
with the original public key. Require `:response-version 1` on 5319.

For the Sturdy Statistics deployment serving only UDP 2002, run both
presets from the [client checkout](https://github.com/Sturdy-Statistics/roughtime-client).

```bash
clojure -M:run :server-name SturdyStatistics
clojure -M:run :server-name SturdyStatistics-goog
```

For another server, use the [explicit address and trusted public key](DEPLOY.md#6-test-the-server)
instead. Expect `:response-version` values `2147483660` (typed drafts 14–19) and `0`
(Google), a ten-second radius (`:radi-micros 10000000`) and a clock skew
within that radius. If a public check fails, the [running-server check](README.md#checking-an-already-running-server)
can test the backend directly on port 12002 using the same trusted key.

### Back on the server

After a minute, check the latest [server counters](README.md#reading-server-statistics)
for sends, errors and drops. Compare entries since the last service restart.

```bash
sudo journalctl -u roughtime -b --grep='UDP server statistics' -n 5 -o cat --no-pager
```

## Credential recovery

If systemd cannot decrypt the credential, preserve the existing identity.
Never run `make -f bootstrap.mk secrets` or `--provision-identity` to repair it.
Follow [RECOVERY.md](RECOVERY.md) from step 1. Choose the saved-password path
(2A) or offline recovery (2B), then follow the existing-host instructions
in steps 3 and 4. Repeat the signed checks after recovery.

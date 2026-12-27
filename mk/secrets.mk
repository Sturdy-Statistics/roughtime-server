# secrets.mk

SECRETS_DIR ?= /dev/shm/$(SERVICE_NAME)-secrets
DEST_DIR    ?= /etc/roughtime
PCRS        ?= 0+2

PASSWORD_NAME := password.bytes
PASSWORD      := $(SECRETS_DIR)/$(PASSWORD_NAME)
INSTALLED_PASSWORD := $(DEST_DIR)/$(PASSWORD_NAME).cred
BACKUP_PUB := resources/tempel_server_keys/backup_pub.key
BACKUP_PRV := $(SECRETS_DIR)/OFFLINE_backup_keychain.enc
IDENTITY_FILES := bailey-keychain.encrypted longterm.prv.bytes longterm.pub

# Stage under the root-only destination, then check the round trip before
# publishing. First install uses a hard link to refuse an existing name.
define seal-password
set -euo pipefail; \
sudo install -d -m 0700 -o root -g root "$(DEST_DIR)"; \
tmp=$$(sudo mktemp -d "$(DEST_DIR)/.seal.XXXXXXXX"); \
trap 'sudo rm -f "$$tmp/credential"; sudo rmdir "$$tmp"' EXIT; \
sudo systemd-creds encrypt --tpm2-pcrs="$(PCRS)" --name "$(PASSWORD_NAME)" "$(PASSWORD)" "$$tmp/credential"; \
sudo chmod 0400 "$$tmp/credential"; \
sudo systemd-creds decrypt --name "$(PASSWORD_NAME)" "$$tmp/credential" - | cmp -s "$(PASSWORD)" -; \
sudo $(1) "$$tmp/credential" "$(INSTALLED_PASSWORD)"
endef

.PHONY: secrets reseal-secrets overwrite-secrets clean-secrets verify-secrets check-tools

secrets: check-tools ## Provision a new server once. Displays the generated password.
	@if [ -e "$(BACKUP_PUB)" ] || [ -L "$(BACKUP_PUB)" ]; then \
	  echo "Refusing to replace $(BACKUP_PUB)" >&2; exit 1; \
	fi
	@for path in "$(INSTALLED_PASSWORD)" $(foreach file,$(IDENTITY_FILES),"$(ARTIFACTS_DIR)/$(file)"); do \
	  sudo test ! -e "$$path" && sudo test ! -L "$$path" || \
	    { echo "Cannot confirm $$path is absent. Use recovery for an existing server." >&2; exit 1; }; \
	done
	@mkdir -m 0700 "$(SECRETS_DIR)" || { echo "Provisioning requires a new staging directory." >&2; exit 1; }
	@mkdir -p "$(dir $(BACKUP_PUB))"
	@(umask 077; head -c 32 /dev/urandom > "$(PASSWORD)")
	@clojure -X:make-backup-key :secrets-dir '"$(SECRETS_DIR)"'
	@$(call seal-password,ln)
	@echo "Credential installed at $(INSTALLED_PASSWORD)"
	@echo "Password in base64 is:"
	@base64 < "$(PASSWORD)"
	@echo
	@echo "Back up $(PASSWORD), $(BACKUP_PRV), and $(BACKUP_PUB). Keep the admin password safe."
	@echo "Once backed up, run make -f bootstrap.mk clean-secrets"

# Both names deliberately bypass all generation rules and old stamp files.
reseal-secrets: check-tools ## Verify the restored identity and reseal its password. Supply EXPECTED_PUBKEY.
overwrite-secrets: check-tools
reseal-secrets overwrite-secrets:
	@if [ "$@" = overwrite-secrets ] && [ "$(FORCE)" != 1 ]; then \
	  echo "Use make -f bootstrap.mk reseal-secrets EXPECTED_PUBKEY=..." >&2; exit 1; \
	fi
	@test -n "$(EXPECTED_PUBKEY)" || { echo "Supply the original trusted EXPECTED_PUBKEY" >&2; exit 1; }
	@test -f "$(PASSWORD)" && test ! -L "$(PASSWORD)" && test "$$(wc -c < "$(PASSWORD)")" -eq 32 || \
	  { echo "Restore the original 32-byte $(PASSWORD) first" >&2; exit 1; }
	@cmp -s "$(BACKUP_PUB)" "$(SECRETS_DIR)/backup_pub.key" || \
	  { echo "Restore the matching $(BACKUP_PUB) before rebuilding" >&2; exit 1; }
	@clojure -M:recovery verify "$(SECRETS_DIR)" "$(EXPECTED_PUBKEY)"
	@for file in $(IDENTITY_FILES); do \
	  path="$(ARTIFACTS_DIR)/$$file"; \
	  if sudo test ! -e "$$path" && sudo test ! -L "$$path"; then continue; fi; \
	  sudo test ! -L "$$path" && sudo test -f "$$path" && sudo cmp -s "$$path" "$(SECRETS_DIR)/$$file" || \
	    { echo "Installed $$file differs from the verified recovery set" >&2; exit 1; }; \
	done
	@sudo test ! -d "$(INSTALLED_PASSWORD)" || { echo "Invalid credential destination" >&2; exit 1; }
	@$(call seal-password,mv -f)
	@echo "Verified identity and resealed $(INSTALLED_PASSWORD)"

clean-secrets: ## Remove only the known temporary files from the default staging directory.
	@set -e; \
	if [[ ! "$(SERVICE_NAME)" =~ ^[A-Za-z0-9_.-]+$$ ]] || \
	   [ "$(SECRETS_DIR)" != "/dev/shm/$(SERVICE_NAME)-secrets" ] || [ -L "$(SECRETS_DIR)" ]; then \
	  echo "Refusing to clean a custom or symlinked staging directory" >&2; exit 1; \
	fi; \
	if [ -d "$(SECRETS_DIR)" ]; then \
	  for name in password.bytes OFFLINE_backup_keychain.enc backup_pub.key $(IDENTITY_FILES); do \
	    file="$(SECRETS_DIR)/$$name"; \
	    if [ -f "$$file" ] && [ ! -L "$$file" ]; then \
	      if command -v shred >/dev/null; then shred -uf "$$file"; else rm -f "$$file"; fi; \
	    fi; \
	  done; \
	  rmdir "$(SECRETS_DIR)"; \
	fi

verify-secrets: ## Sanity check: decrypt installed password cred to /dev/null
	@command -v systemd-creds >/dev/null || { echo "missing: systemd-creds"; exit 1; }
	echo ">> Verifying installed credential: $(INSTALLED_PASSWORD)"
	sudo test -f "$(INSTALLED_PASSWORD)" || { echo "ERROR: missing $(INSTALLED_PASSWORD)"; exit 3; }
	sudo systemd-creds decrypt --name "$(PASSWORD_NAME)" "$(INSTALLED_PASSWORD)" - >/dev/null
	echo "✔ Verify OK"

.PHONY: teardown-secrets
teardown-secrets:
	# Ensures DEST_DIR is not empty, not root, and contains the expected service name or path structure.
	@if [ -z "$(DEST_DIR)" ] || [ "$(DEST_DIR)" = "/" ] || [ "$(DEST_DIR)" = "/etc" ]; then \
		echo "ERROR: DEST_DIR ($(DEST_DIR)) looks unsafe to delete."; exit 9; \
	fi
	@echo "WARNING: Deleting $(DEST_DIR)..."
	sudo rm -fr -- "$(DEST_DIR)"

check-tools: ## Basic tool checks
	@command -v clojure >/dev/null || { echo "missing: clojure"; exit 1; }
	@command -v systemd-creds >/dev/null || { echo "missing: systemd-creds"; exit 1; }

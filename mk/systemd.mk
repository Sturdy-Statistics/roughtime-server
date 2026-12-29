# systemd.mk

SERVICE_SRC  ?= conf/$(SERVICE_NAME).service
UNIT_DEST    ?= /etc/systemd/system/$(SERVICE_NAME).service

# ==========================================================================
# systemd management

.PHONY: server-install server-enable server-restart server-stop server-status server-logs server-uninstall

# Always refresh the base unit on explicit P-384 setup. Older units ignore
# the drop-in. Regular upgrades replace only the base and retain the selection.
.PHONY: server-install-p384
server-install-p384: ## Select experimental P-384 on its dedicated host without starting it

$(UNIT_DEST) server-install-p384: $(SERVICE_SRC)
	@echo ">> Installing systemd unit: $< -> $(UNIT_DEST)"
	test -f "$<" || { echo "ERROR: missing $<"; exit 1; }

	# analyze before install
	sudo systemd-analyze verify "$<" || { echo "ERROR: Unit verify FAILED"; exit 2; }
	sudo install -C -m 0644 "$<" "$(UNIT_DEST)"
	if [[ "$@" == server-install-p384 ]]; then \
	  sudo install -D -m 0644 conf/p384.conf "$(UNIT_DEST).d/10-p384.conf"; \
	fi

	# analyze before reload -- belt and suspenders
	@sudo systemd-analyze verify "$(UNIT_DEST)"
	sudo systemctl daemon-reload

server-install: $(UNIT_DEST) ## Install systemd unit and daemon-reload

# A fixed transient unit name prevents overlapping runs. Pass the credential
# variable through Make and the shell so systemd resolves it for this job.
.PHONY: provision-p384
provision-p384: ## Create a new experimental P-384 identity once using the staged JAR
	sudo systemd-run --unit=roughtime-provision --wait --collect --pipe \
	  -p User=roughtime -p Group=roughtime -p WorkingDirectory=/opt/roughtime \
	  -p UMask=0077 \
	  -p LoadCredentialEncrypted=password.bytes:/etc/roughtime/password.bytes.cred \
	  /usr/bin/java -jar /opt/roughtime/current-standalone.jar \
	  --key-type ecdsa-p384 --provision-identity --tpm-secrets-dir '$${CREDENTIALS_DIRECTORY}'

server-enable: | $(UNIT_DEST) ## Enable and start after provisioning or restoring the identity
	@echo ">> Enabling and starting $(SERVICE_NAME)..."
	sudo systemctl enable --now "$(SERVICE_NAME)"
	$(SUBMAKE) server-status

server-restart: | $(UNIT_DEST) ## Restart the service and show status
	@echo ">> Restarting $(SERVICE_NAME)..."
	sudo systemctl restart "$(SERVICE_NAME)"
	sudo journalctl -u "$(SERVICE_NAME)" -f

server-stop: ## Stop the service and show last 20 log lines
	@echo ">> Stopping $(SERVICE_NAME)..."
	sudo systemctl stop "$(SERVICE_NAME)"
	$(SUBMAKE) server-status

server-status: ## Show service status and recent logs
	@sudo systemctl is-active --quiet "$(SERVICE_NAME)" && echo "Status: ACTIVE" || echo "Status: INACTIVE"
	sudo systemctl status "$(SERVICE_NAME)" --no-pager || true
	echo "--- Recent Logs ---"
	sudo journalctl -u "$(SERVICE_NAME)" -n 20 --no-pager

server-logs: ## Follow logs
	sudo journalctl -u "$(SERVICE_NAME)" -f

server-uninstall: ## Stop/disable and remove the unit
	sudo systemctl disable --now "$(SERVICE_NAME)" || true
	sudo rm -f "$(UNIT_DEST)"
	sudo systemctl daemon-reload

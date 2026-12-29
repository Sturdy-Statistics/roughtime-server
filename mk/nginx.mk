# nginx.mk

NGINXDIR   ?= /etc/nginx
NGINX_MAIN ?= $(NGINXDIR)/nginx.conf
STREAMD    ?= $(NGINXDIR)/stream.conf.d

# Files in this repo
CONF_JSON_SRC    ?= conf/json_stream.conf
CONF_UDP_SRC     ?= conf/nginx-roughtime.conf

# Destination paths
CONF_JSON_DEST   ?= $(STREAMD)/00-json_stream_log.conf
CONF_STREAM_DEST ?= $(STREAMD)/roughtime_serve.conf

# ==========================================================================
# setup nginx

.PHONY: nginx nginx-config nginx-check-stream-include nginx-enable nginx-test nginx-clean

nginx: nginx-config ## Install and activate the Ed25519 proxy on UDP 2002 and 5319
	$(SUBMAKE) nginx-enable
	$(SUBMAKE) nginx-test

$(STREAMD):
	@echo ">> Ensuring stream directory: $(STREAMD)"
	sudo install -d -m 0755 "$@"

$(CONF_JSON_DEST): $(CONF_JSON_SRC) | $(STREAMD)
	@echo ">> Installing JSON stream log -> $(CONF_JSON_DEST)"
	sudo install -D -m 0644 "$<" "$@"

$(CONF_STREAM_DEST): $(CONF_UDP_SRC) | $(STREAMD)
	@echo ">> Installing UDP RoughTime conf -> $(CONF_STREAM_DEST)"
	sudo install -D -m 0644 "$<" "$@"

nginx-config: $(CONF_JSON_DEST) $(CONF_STREAM_DEST) ## Install and check the Ed25519 listeners on 2002 and 5319
	$(SUBMAKE) nginx-check-stream-include

# Replace the same managed file even when the dual-port copy is newer.
.PHONY: nginx-config-p384
nginx-config-p384: $(CONF_JSON_DEST) | $(STREAMD) ## Install and check UDP 5319 only on the P-384 host
	sudo install -D -m 0644 conf/nginx-roughtime-p384.conf "$(CONF_STREAM_DEST)"
	$(SUBMAKE) nginx-check-stream-include

nginx-check-stream-include: ## Validate nginx and confirm it loads both managed snippets
	@dump=$$(sudo nginx -T -c "$(NGINX_MAIN)") || exit 1; \
	for file in "$(CONF_JSON_DEST)" "$(CONF_STREAM_DEST)"; do \
	  if ! grep -Fqx "# configuration file $$file:" <<< "$$dump"; then \
	    echo "nginx did not load $$file. Check 'include $(STREAMD)/*.conf;' inside stream {}." >&2; \
	    exit 1; \
	  fi; \
	done

nginx-enable: ## Enable and start nginx (idempotent)
	@echo ">> Enabling and starting nginx..."
	sudo systemctl enable --now nginx

nginx-test: ## Validate nginx config and reload if valid
	@echo ">> Validating and reloading Nginx..."
	sudo nginx -t
	sudo systemctl reload nginx

nginx-clean: ## Remove installed stream configs (does not edit nginx.conf)
	@echo ">> Removing stream configs..."
	sudo rm -f "$(CONF_JSON_DEST)" "$(CONF_STREAM_DEST)"
	sudo systemctl reload nginx

# Keep the CLI and the output parser in test/roughtime_server/interop.clj in sync.
DEBUG_VERSION := v1.28.5
DEBUG_CLI := target/interop/$(DEBUG_VERSION)/roughtime-debug

$(DEBUG_CLI):
	@mkdir -p "$(@D)"
	GOBIN="$(abspath $(@D))" go install github.com/tannerryan/roughtime/cmd/roughtime-debug@$(DEBUG_VERSION)

# A standalone local check. Never fetch the server repo, stage a jar or restart a service.
.PHONY: predeploy predeploy-running
predeploy: $(DEBUG_CLI) ## Check a temporary loopback server (RT_JAR or RT_LOCAL_PROTOCOL=1)
predeploy-running: $(DEBUG_CLI) ## Check an existing loopback server (RT_PORT, RT_PUBKEY)

predeploy predeploy-running:
ifdef RT_JAR
	clojure -Scp "$(RT_JAR):test" -M -m roughtime-server.interop "$<" "$@"
else ifeq ($(RT_LOCAL_PROTOCOL),1)
	clojure -M:local-protocol:interop "$<" "$@"
else
	clojure -M:interop "$<" "$@"
endif

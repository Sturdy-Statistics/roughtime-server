(ns roughtime-server.config-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]))

(deftest server-invocations
  (is (= 2002 (:port (config/parse! []))))
  (is (= 1 (:port (config/parse! ["-p" "1"]))))
  (is (= 65535 (:port (config/parse! ["--port=65535"]))))
  (is (= "/tmp/a=b" (:artifacts-dir (config/parse! ["--artifacts-dir=/tmp/a=b"]))))
  (is (= "::1" (:host (config/parse! [":host" "::1"]))))
  (testing "the systemd unit uses keyword arguments"
    (let [args [":tpm-secrets-dir" "/run/credentials/roughtime.service"
                ":artifacts-dir" "artifacts" ":log-path" "/opt/roughtime/logs/roughtime.log"
                ":host" "127.0.0.1" ":port" "12002"]]
      (is (= ["/run/credentials/roughtime.service" "artifacts" "/opt/roughtime/logs/roughtime.log"
              "127.0.0.1" 12002]
             ((juxt :tpm-secrets-dir :artifacts-dir :log-path :host :port)
              (config/parse! args))))))
  (testing "first install and explicit booleans"
    (is (true? (:provision-identity (config/parse! ["--provision-identity"
                                                   "--tpm-secrets-dir" "/run/credentials/service"]))))
    (is (true? (:provision-identity (config/parse! [":provision-identity" "true"]))))
    (is (false? (:provision-identity (config/parse! ["--provision-identity" "false"]))))
    (is (false? (:provision-identity (config/parse! ["--provision-identity=false"]))))))

(deftest explicit-key-type
  (is (= "ed25519" (:key-type (config/parse! []))))
  (is (= "ed25519" (:key-type (config/parse! ["--key-type" "ed25519"]))))
  (doseq [args [["--key-type=ecdsa-p384" "--provision-identity"]
                [":key-type" "ecdsa-p384"]]]
    (is (= "ecdsa-p384" (:key-type (config/parse! args)))))
  (is (re-find #"--key-type.*ecdsa-p384" (config/usage)))
  (doseq [args [["--key-type"] ["--key-type=unknown"] ["--key-type" "--provision-identity"]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"key-type" (config/parse! args)))))

(deftest reject-invalid-options
  (doseq [[args diagnostic]
          [[["--max-bacth-size" "32"] #"max-bacth-size"]
           [[":porrt" "2002"] #"porrt"]
           [["stray" "--port" "2002"] #"stray"]
           [["--host" "localhost" "extra"] #"extra"]
           [["--port" "2002" "--" "extra"] #"extra"]
           [["--port"] #"port"]
           [["-p" "abc"] #"port"]
           [[":port" "0"] #"port.*1.*65535"]
           [["--port" "65536"] #"port.*1.*65535"]
           [["--port" "-1"] #"port.*1.*65535"]
           [["--port=-1"] #"port.*1.*65535"]
           [["--host" ""] #"host"]
           [["--log-path"] #"log-path"]
           [["--tpm-secrets-dir" " "] #"tpm-secrets-dir"]]]
    (testing (pr-str args)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo diagnostic (config/parse! args))))))

(deftest reject-ambiguous-provisioning
  (doseq [args [["--key-type" "ecdsa-p384" "--key-type" "ed25519" "--provision-identity"]
                ["--key-type" "bad" "--key-type" "ecdsa-p384"]
                [":key-type" "ecdsa-p384" ":key-type" "ed25519"]
                ["--provision-identity" "--key-type=bad" ":key-type" "ecdsa-p384"]
                ["--provision-identity" ":key-type" "ed25519" "--key-type=ecdsa-p384"]
                ["--provision-identity" "no"]
                ["--provision-identity" "0"]
                [":provision-identity" "flase"]
                ["--provision-identity="]
                ["--provision-identity=true=no"]
                ["--artifacts-dir=--provision-identity"]
                ["--provision-identity" "--artifact-dir" "elsewhere"]
                ["--provision-identity" "--babashka.cli/typo"]
                ["--provision-identity" "-babashka.cli/typo" "value"]
                ["--provision-identity" "--artifacts-dir" ""]
                ["--provision-identity" "--no-artifacts-dir"]
                [":provision-identity" ":artifacts-dir" ":tpm-secrets-dir"]]]
    (testing (pr-str args)
      (is (thrown? clojure.lang.ExceptionInfo (config/parse! args))))))

(deftest help-and-errors-stop-before-startup
  (let [unexpected (fn [& _] (throw (AssertionError. "Unexpected server startup")))
        original (config/config)]
    (with-redefs [core/init-logging! unexpected core/init-bailey! unexpected]
      (doseq [[args exit diagnostic]
              [[["--help"] 0 #"--help"]
               [["-h"] 0 #"--port"]
               [[":help"] 0 #"--provision-identity"]
               [["--provision-identity" "--help"] 0 #"--help"]
               [["--provision-identity" "--artifact-dir" "elsewhere"] 1 #"artifact-dir"]
               [["--provision-identity" "no"] 1 #"Unexpected argument no"]
               [["--port" "65536"] 1 #"port"]
               [["--max-batch-size" "1025"] 1 #"max-batch-size"]]]
        (testing (pr-str args)
          (let [out (java.io.StringWriter.)
                err (java.io.StringWriter.)
                status (binding [*out* out *err* err] (core/run-cli args))]
            (is (= exit status))
            (is (re-find diagnostic (str (if (zero? exit) out err))))
            (is (empty? (str (if (zero? exit) err out))))
            (is (= original (config/config)))))))))

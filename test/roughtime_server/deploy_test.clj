(ns roughtime-server.deploy-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [roughtime-server.config :as config]))

(defn- dry-run [target]
  ;; A dry run never creates the build stamp. Use an existing file instead.
  (shell/sh "make" "-n" "-f" "server.mk" "INSTALLED_STAMP=server.mk" target))

(deftest first-install-requires-explicit-provisioning
  (let [help (:out (shell/sh "make" "-f" "server.mk" "help"))
        {:keys [exit out err]} (dry-run "server")]
    (is (str/includes? help "DEPLOY.md"))
    (is (pos? exit))
    (is (re-find #"DEPLOY\.md.*install-jar.*--provision-identity.*server-enable" err))
    (is (str/includes? err "RECOVERY.md"))
    (is (not (re-find #"git fetch|clojure|sudo|systemctl" out)))))

(deftest existing-identities-never-require-provisioning
  ;; Recovery installs the JAR and enables the service in separate steps.
  (doseq [target ["install-jar" "server-enable" "deploy"]]
    (let [{:keys [exit out err]} (dry-run target)]
      (is (zero? exit) err)
      (is (not (str/includes? out "--provision-identity")) target))))

;; Run the real Make recipes without privileges or an installed systemd.
(defn- with-service [check!]
  (fs/with-temp-dir [dir]
    (let [sudo (fs/file dir "sudo")
          unit (str (fs/path dir "roughtime.service"))
          calls (str (fs/path dir "calls"))
          run! (fn [target]
                 (shell/sh "make" "-f" "server.mk" (str "UNIT_DEST=" unit) target
                           :env {"PATH" (str dir ":/usr/bin:/bin") "CALLS" calls}))]
      (spit sudo "#!/bin/bash
set -eu
echo \"$*\" >> \"$CALLS\"
case $1 in
  install) dst=\"${@: -1}\"; mkdir -p \"$(dirname \"$dst\")\"; cp \"${@: -2:1}\" \"$dst\" ;;
  systemd-analyze) test \"$2\" = verify && test -s \"$3\" ;;
  systemctl) test \"$2\" = daemon-reload ;;
  systemd-run) if test -f \"$CALLS.fail\"; then exit 1; fi ;;
  *) exit 99 ;;
esac\n")
      (fs/set-posix-file-permissions sudo "rwx------")
      (check! run! unit calls))))

(defn- service-options [unit key-args]
  ;; Exercise the whole CLI. Babashka cannot mix :keyword and --long options.
  ;; The unit uses an unbraced $VAR for zero or two extra words.
  (let [command (str/replace (slurp unit) #"\\\n\s*" " ")
        args (second (re-find #"(?m)^ExecStart=.*current-standalone\.jar (.*)$" command))]
    (-> args
        (str/replace "$ROUGHTIME_KEY_ARGS" key-args)
        (str/replace "\"" "")
        str/trim
        (str/split #"\s+")
        config/parse!)))

(deftest persistent-p384-service-selection
  (with-service
    (fn [run! unit calls]
      (let [override (str unit ".d/10-p384.conf")]
        (is (zero? (:exit (run! "server-install"))))
        (is (not (fs/exists? override)))
        ;; An empty standalone $VAR disappears, preserving pre-P-384 JARs.
        (let [base (slurp unit)]
          (is (str/includes? base "Environment=ROUGHTIME_KEY_ARGS=\n"))
          (is (not (re-find #"key-type|provision-identity" base)))
          (is (= "ed25519" (:key-type (service-options unit "")))))
        ;; A pre-P-384 unit may have a newer mtime than the checkout.
        (spit unit "[Service]\nExecStart=/old-release\n")
        (spit calls "")
        (let [{:keys [exit err]} (run! "server-install-p384")]
          (is (zero? exit) err)
          (when (zero? exit)
            (is (= (slurp "conf/roughtime.service") (slurp unit)))
            (is (str/starts-with? (slurp override) "[Service]\n"))
            (is (str/includes? (slurp calls) (str "systemd-analyze verify " unit)))
            (is (str/ends-with? (str/trim (slurp calls)) "systemctl daemon-reload"))
            ;; A later base-unit upgrade must retain the host's selection.
            (fs/delete unit)
            (is (zero? (:exit (run! "server-install"))))
            (let [args (second (re-find #"(?m)^Environment=\"ROUGHTIME_KEY_ARGS=(.+)\"$"
                                         (slurp override)))
                  opts (service-options unit args)]
              (is (= "ecdsa-p384" (:key-type opts)))
              (is (not (:provision-identity opts)))
              (is (= ["127.0.0.1" 12002] ((juxt :host :port) opts))))))))))

(deftest explicit-p384-provisioning
  (with-service
    (fn [run! unit calls]
      (let [{:keys [exit err]} (run! "provision-p384")]
        (is (zero? exit) err)
        (when (zero? exit)
          (let [command (str/trim (slurp calls))
                [job args] (str/split command #" /usr/bin/java -jar /opt/roughtime/current-standalone\.jar ")
                opts (config/parse! (str/split args #"\s+"))]
            (is (str/starts-with? job "systemd-run "))
            (doseq [option ["--unit=roughtime-provision" "--wait" "--collect" "--pipe"
                            "User=roughtime" "Group=roughtime" "WorkingDirectory=/opt/roughtime"
                            "UMask=0077" "LoadCredentialEncrypted=password.bytes:/etc/roughtime/password.bytes.cred"]]
              (is (str/includes? job option) option))
            (is (= "ecdsa-p384" (:key-type opts)))
            (is (true? (:provision-identity opts)))
            ;; The manager supplies this path, never the invoking shell.
            (is (= "${CREDENTIALS_DIRECTORY}" (:tpm-secrets-dir opts)))
            (is (= "artifacts" (:artifacts-dir opts))))
          (spit (str calls ".fail") "")
          (is (pos? (:exit (run! "provision-p384"))))
          (is (not (fs/exists? unit)))
          (is (not (str/includes? (slurp calls) "systemctl"))))))))

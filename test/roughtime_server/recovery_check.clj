(ns roughtime-server.recovery-check
  "Opt-in disaster recovery drill. All credentials and UDP endpoints are disposable."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [roughtime-protocol.client :as client]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.server-udp :as udp]
            [sturdy.fs :as sfs])
  (:import (java.io File)
           (java.security SecureRandom)
           (java.util.concurrent TimeUnit)))

(def ^:private identity-files ["longterm.prv.bytes" "longterm.pub" "bailey-keychain.encrypted"])
(def ^:private resource "resources/tempel_server_keys/backup_pub.key")
(def ^:private offline-key "OFFLINE_backup_keychain.enc")

(defn- check! [ok message]
  (when-not ok (throw (ex-info message {}))))

(defn- password! [dir]
  (let [file (fs/create-file (fs/path dir "password.bytes") {:posix-file-permissions "rw-------"})]
    (sfs/spit-bytes! file (.generateSeed (SecureRandom.) 32) {:perms "r--------"})))

(defn- probe! [key-type pin]
  (config/load! ["--key-type" key-type])
  (#'core/init-bailey!)
  (core/install-new-cert!)
  (let [receiver (udp/run-server! "127.0.0.1" 0)
        stop! (core/launch-pipeline! receiver)
        port (.getPort (.getLocalAddress (:channel receiver)))
        version (case key-type "ed25519" 0x8000000c "ecdsa-p384" 0x80000384)
        peer {:addresses [{:protocol "udp" :address (str "127.0.0.1:" port)}]
              :public-key pin :public-key-type key-type :version-no version}
        verify! #(check! (= version (:response-version (client/process-time (client/make-request peer))))
                         "Unexpected signed version")]
    (try
      (verify!)
      (let [online (:online-prv!! @core/cert)]
        (core/install-new-cert!)
        (check! (not= online (:online-prv!! @core/cert)) "Online key was not renewed"))
      (verify!)
      (finally (stop!)))))

;; Run each stage in a fresh JVM. Use only the test host's resource directory,
;; even if the checkout already contains a backup public key.
(defn- run-child! [host admin-password main args]
  (let [cp (->> (str/split (System/getProperty "java.class.path") #":")
                (map fs/absolutize)
                (remove #{(fs/absolutize "resources")})
                (cons (fs/path host "resources"))
                (str/join File/pathSeparator))
        cmd (into [(str (System/getProperty "java.home") "/bin/java")
                   (str "-Droughtime.test.host=" host)
                   "-cp" cp "clojure.main" "-m" main] args)
        builder (doto (ProcessBuilder. ^java.util.List cmd)
                  (.directory (fs/file host))
                  (.redirectErrorStream true))
        env (.environment builder)
        _ (if admin-password
            (.put env "TEMPEL_ADMIN_PASSWORD" admin-password)
            (.remove env "TEMPEL_ADMIN_PASSWORD"))
        proc (.start builder)
        output (future (slurp (.getInputStream proc)))]
    (try
      (check! (.waitFor proc 120 TimeUnit/SECONDS) "Child JVM timed out")
      {:exit (.exitValue proc) :out @output}
      (finally
        (when (.isAlive proc) (.destroyForcibly proc))))))

(defn- child! [host admin-password main & args]
  (let [{:keys [exit out]} (run-child! host admin-password main args)]
    (check! (zero? exit) (str "Recovery stage failed: " (first args) "\n" out))))

(defn- check-missing-input! [host key-type file diagnostic]
  ;; Run the normal entry point with a real provisioned identity and exactly
  ;; one missing input. Restore it before testing the next startup.
  (let [path (fs/path host file)
        saved (fs/path host "held-aside")]
    (fs/move path saved)
    (try
      (let [{:keys [exit out]} (run-child! host nil "roughtime-server.core" ["--key-type" key-type])]
        (check! (and (= 1 exit) (str/includes? out diagnostic))
                (str "Expected startup to identify missing " file " and exit 1"))
        (check! (not (fs/exists? path)) (str "Startup recreated " file))
        (println "PASS missing" file "reported at startup with exit 1"))
      (finally (fs/move saved path)))))

(defn- host! [root name]
  (let [host (fs/path root name)]
    (doseq [sub ["logs" "secrets" "artifacts" "resources/tempel_server_keys"]]
      (fs/create-dirs (fs/path host sub)))
    host))

(defn- install-and-probe! [root stage key-type pin name]
  (let [host (host! root name)]
    (child! host nil "roughtime-server.recovery" "verify" (str stage) pin)
    (fs/copy (fs/path stage "backup_pub.key") (fs/path host resource))
    ;; Emulate the credential file supplied by systemd to the service user.
    (fs/copy (fs/path stage "password.bytes") (fs/path host "secrets/password.bytes"))
    (fs/set-posix-file-permissions (fs/path host "secrets/password.bytes") "r--------")
    (doseq [file identity-files]
      (fs/copy (fs/path stage file) (fs/path host "artifacts" file)))
    (child! host nil "roughtime-server.recovery-check" "probe" key-type pin)
    (println "PASS" name "UDP responses verified before and after online key renewal")))

(defn- drill! [key-type]
  (println "Checking recovery for" key-type)
  (fs/with-temp-dir [root]
    (let [source (host! root "source")
          backup (fs/create-dir (fs/path root "backup"))
          admin (str (random-uuid))]
      (child! source admin "roughtime-server.recovery-check" "provision" key-type)
      (let [pin (:b64 (sfs/slurp-edn (fs/path source "artifacts/longterm.pub")))]
        ;; Normal startup must also work with the admin backup kept offline.
        (fs/move (fs/path source "secrets" offline-key) (fs/path root offline-key))
        (check-missing-input! source key-type resource "tempel_server_keys/backup_pub.key")
        (check-missing-input! source key-type "secrets/password.bytes" "Missing or unreadable server credential:")
        (child! source nil "roughtime-server.recovery-check" "probe" key-type pin)
        (doseq [file identity-files]
          (fs/copy (fs/path source "artifacts" file) (fs/path backup file)))
        (fs/copy (fs/path source resource) (fs/path backup "backup_pub.key"))
        (fs/copy (fs/path source "secrets/password.bytes") (fs/path backup "password.bytes"))
        (fs/delete-tree source)
        (println "PASS original identity verified, source host removed")
        (install-and-probe! root backup key-type pin "saved-password")
        ;; Lose every copy of the server password before using the offline key.
        (fs/delete-tree (fs/path root "saved-password"))
        (fs/delete (fs/path backup "password.bytes"))
        (fs/move (fs/path root offline-key) (fs/path backup offline-key))
        (let [stage (fs/create-dir (fs/path root "rewrapped") {:posix-file-permissions "rwx------"})]
          (password! stage)
          (child! root admin "roughtime-server.recovery"
                  "recover-offline" (str backup) (str stage) pin)
          (install-and-probe! root stage key-type pin "offline-key"))))))

(defn -main [& [stage key-type pin]]
  (try
    (when stage
      (check! (and (System/getProperty "roughtime.test.host")
                   (fs/same-file? "." (System/getProperty "roughtime.test.host")))
              "Run clojure -M:recovery-test without arguments"))
    (case stage
      "provision" (do (password! "secrets")
                      (keys/make-backup-key {:secrets-dir "secrets"})
                      (core/-main "--provision-identity" "--key-type" key-type))
      "probe" (probe! key-type pin)
      nil (doseq [scheme ["ecdsa-p384" "ed25519"]] (drill! scheme)))
    (shutdown-agents)
    (System/exit 0)
    (catch Exception ex
      (binding [*out* *err*] (println (ex-message ex)))
      (System/exit 1))))

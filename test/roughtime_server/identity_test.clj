(ns roughtime-server.identity-test
  (:require [babashka.fs :as fs]
            [bailey.core :as bailey]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [roughtime-protocol.cert :as cert]
            [roughtime-protocol.compat :as compat]
            [roughtime-protocol.p384 :as p384]
            [roughtime-protocol.server :as protocol]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.srv :as srv]
            [roughtime-protocol.util :as u]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [taoensso.telemere :as t]))

(defn- with-artifacts [f]
  (fs/with-temp-dir [dir]
    ;; Keep the test private key in memory. Only a placeholder goes to disk.
    (let [secret (atom nil)]
      (with-redefs [config/config (constantly {:artifacts-dir (str dir) :tpm-secrets-dir (str dir)})
                    bailey/encrypt (fn [bs] (reset! secret (aclone ^bytes bs)) (byte-array 1))
                    bailey/decrypt (fn [_] (aclone ^bytes @secret))]
        (t/with-min-level :warn
          (f (fs/path dir "longterm.prv.bytes") (fs/path dir "longterm.pub")))))))

(deftest provision-p384-once
  (with-artifacts
    (fn [private public]
      (let [opts (assoc (config/config) :key-type "ecdsa-p384")]
        (with-redefs [config/config (constantly opts)]
          (with-out-str (keys/make-secrets)))
        (let [{:keys [public-key-type hex b64]} (keys/read-longterm-public-key)]
          (is (= "ecdsa-p384" public-key-type))
          (is (= 52 (count (u/b64->bytes b64))))
          (is (= hex (u/bytes->hex-string (u/b64->bytes b64)))))
        (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions private))))
        (let [saved (slurp (str public))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"overwrite" (keys/make-secrets)))
          (is (= saved (slurp (str public)))))))))

(deftest load-provisioned-p384
  (with-artifacts
    (fn [_ public]
      (let [opts (assoc (config/config) :key-type "ecdsa-p384")]
        (with-redefs [config/config (constantly opts)]
          (with-out-str (keys/make-secrets))
          (let [pin (keys/read-longterm-public-key)
                raw (u/b64->bytes (:b64 pin))
                certs (keys/mint-certificate 60)
                v compat/p384-version]
            (is (= [v] (filter integer? (keys certs))))
            (is (cert/verify-cert? (certs v) (p384/decode-public-key raw) {:version v}))
            (is (u/bytes= (srv/srv-value raw) (:srv certs)))
            (with-redefs [protocol/mint-p384-certificate-map (constantly (dissoc certs :srv))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SRV" (keys/mint-certificate 60))))
            (let [other (p384/encode-public-key (.getPublic (p384/gen-key-pair)))]
              (spit (str public) (pr-str (assoc pin :b64 (u/bytes->b64 other)
                                                    :hex (u/bytes->hex-string other))))
              (is (thrown? clojure.lang.ExceptionInfo (keys/mint-certificate 60))))))))))

(deftest require-the-configured-key-type
  (doseq [[provision start] [["ecdsa-p384" "ed25519"] ["ed25519" "ecdsa-p384"]]]
    (with-artifacts
      (fn [_ public]
        (let [opts (config/config)]
          (with-redefs [config/config (constantly (assoc opts :key-type provision))]
            (with-out-str (keys/make-secrets)))
          (spit (config/bailey-keychain-path) "existing")
          (let [original (slurp (str public))]
            (with-redefs [config/config (constantly (assoc opts :key-type start))
                          bailey/decrypt (fn [_] (throw (AssertionError. "unexpected decryption")))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"key-type"
                                    (keys/check-startup-identity! false)))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"key-type"
                                    (keys/mint-certificate 60))))
            (is (= original (slurp (str public))))))))))

(deftest minting-never-creates-an-identity
  (with-artifacts
    (fn [private public]
      (is (thrown? clojure.lang.ExceptionInfo (keys/mint-certificate 60)))
      (is (not (fs/exists? private)))
      (is (not (fs/exists? public))))))

(deftest certificate-covers-the-common-signing-window
  (with-artifacts
    (fn [_ _]
      (with-out-str (keys/make-secrets))
      ;; Google and early MJD drafts preserve fractional seconds. Newer
      ;; drafts truncate the end of the eight days to a whole second.
      (with-redefs [u/now-micros (fn ^long [] 1700000000123456)
                    u/now-seconds (fn ^long [] 1700000000)]
        (is (= [1700000000123456 1700691200000000]
               (:validity-micros (keys/mint-certificate core/online-key-lifetime-secs))))))))

(deftest provision-once-and-preserve-the-surviving-key
  (with-artifacts
    (fn [private public]
      (with-out-str (keys/make-secrets))
      (is (some? (:online-prv!! (keys/mint-certificate 60))))
      (is (thrown? clojure.lang.ExceptionInfo (with-out-str (keys/make-secrets))))
      (let [original (slurp (str public))]
        (fs/delete private)
        (is (thrown? clojure.lang.ExceptionInfo (keys/mint-certificate 60)))
        (is (thrown? clojure.lang.ExceptionInfo (with-out-str (keys/make-secrets))))
        (is (not (fs/exists? private)))
        (is (= original (slurp (str public))))))))

(deftest missing-or-mismatched-public-key
  (with-artifacts
    (fn [private public]
      (with-out-str (keys/make-secrets))
      (let [other (sign/format-public-key (.getPublic (sign/gen-ed25519-kp)))]
        (spit (str public) (pr-str other))
        (is (thrown? clojure.lang.ExceptionInfo (keys/mint-certificate 60)))
        (is (= other (keys/read-longterm-public-key))))
      (fs/delete public)
      (is (thrown? clojure.lang.ExceptionInfo (keys/mint-certificate 60)))
      (is (thrown? clojure.lang.ExceptionInfo (with-out-str (keys/make-secrets))))
      (is (fs/exists? private))
      (is (not (fs/exists? public))))))

(deftest startup-requires-existing-signing-files-and-keychain
  (with-artifacts
    (fn [_ _]
      (let [initialized? (atom false)]
        (with-redefs [bailey/init! (fn [_] (reset! initialized? true))]
          (is (thrown? clojure.lang.ExceptionInfo (#'core/init-bailey!)))
          (with-out-str (keys/make-secrets))
          (is (thrown? clojure.lang.ExceptionInfo (#'core/init-bailey!)))
          (is (not @initialized?))
          (is (not (fs/exists? (config/tpm-password-path)))))))))

(defn- with-startup-inputs [check!]
  (fs/with-temp-dir [dir]
    (let [opts {:artifacts-dir (str dir) :tpm-secrets-dir (str (fs/path dir "credentials"))}
          password (fs/path dir "credentials/password.bytes")
          backup (fs/path dir "backup_pub.key")
          initialized? (atom false)]
      ;; Stand-ins for the inputs checked before Bailey is allowed to start.
      (doseq [file ["longterm.pub" "longterm.prv.bytes" "bailey-keychain.encrypted"]]
        (spit (str (fs/path dir file)) "existing"))
      (fs/create-dir (fs/parent password))
      (with-redefs [config/config (constantly opts)
                    bailey/init! (fn [_] (reset! initialized? true))
                    io/resource (fn [resource]
                                  (when (and (= "tempel_server_keys/backup_pub.key" resource)
                                             (fs/exists? backup))
                                    (io/as-url (fs/file backup))))]
        (check! password backup)
        (is (not @initialized?))))))

(deftest missing-backup-public-resource
  (with-startup-inputs
    (fn [password backup]
      (spit (str password) (apply str (repeat 32 "x")))
      (fs/set-posix-file-permissions password "r--------")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"tempel_server_keys/backup_pub.key"
                            (#'core/init-bailey!)))
      (is (not (fs/exists? backup))))))

(deftest missing-server-credential
  (with-startup-inputs
    (fn [password backup]
      (spit (str backup) "present")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"credentials/password\.bytes"
                            (#'core/init-bailey!)))
      (is (not (fs/exists? password))))))

(deftest provisioning-requires-the-binary-server-password
  (fs/with-temp-dir [dir]
    (let [password (fs/path dir "password.bytes")
          opts {:artifacts-dir (str dir) :tpm-secrets-dir (str dir) :provision-identity true}
          initialized? (atom false)]
      (with-redefs [config/config (constantly opts)
                    bailey/init! (fn [_] (reset! initialized? true))
                    io/resource (constantly (io/as-url (fs/file dir)))]
        (doseq [length [0 31 44]]
          (spit (str password) (apply str (repeat length "x")))
          (fs/set-posix-file-permissions password "r--------")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"32 bytes" (#'core/init-bailey!)))
          (fs/delete password))
        (is (not @initialized?))
        (is (empty? (fs/list-dir dir)))))))

(deftest refuse-to-replace-either-half-of-the-backup-keypair
  ;; Cleanup removes the offline copy from the host. The public resource
  ;; left in the build checkout must still prevent accidental regeneration.
  (doseq [existing ["tempel_server_keys/backup_pub.key" "OFFLINE_backup_keychain.enc"]]
    (fs/with-temp-dir [dir]
      (fs/create-dirs (fs/path dir "tempel_server_keys"))
      (spit (str (fs/path dir existing)) "existing")
      (let [calls (atom 0)]
        (with-redefs [bailey/generate-backup-keys! (fn [_] (swap! calls inc))]
          (is (thrown? clojure.lang.ExceptionInfo
                       (keys/make-backup-key {:secrets-dir dir :resources-dir dir})))
          (is (zero? @calls)))))))

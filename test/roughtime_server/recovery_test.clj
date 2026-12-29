(ns roughtime-server.recovery-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.p384 :as p384]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.util :as u]
            [roughtime-server.recovery :as recovery]
            [sturdy.fs :as sfs]
            [taoensso.tempel :as tempel]))

(defn- identity-pair [key-type]
  (case key-type
    "ed25519" (let [kp (sign/gen-ed25519-kp)]
                [kp (sign/format-public-key (.getPublic kp))])
    "ecdsa-p384" (let [kp (p384/gen-key-pair)]
                   [kp {:public-key-type key-type
                        :b64 (u/bytes->b64 (p384/encode-public-key (.getPublic kp)))}])))

(defn- stage! [dir key-type]
  (let [password (byte-array 32 (byte 42))
        backup (tempel/keychain {})
        server (tempel/keychain {})
        [signing pub] (identity-pair key-type)]
    (sfs/spit-bytes! (fs/path dir "password.bytes") password)
    (sfs/spit-bytes! (fs/path dir "backup_pub.key") (tempel/keychain-freeze-public backup))
    (sfs/spit-bytes! (fs/path dir "bailey-keychain.encrypted")
                     (tempel/keychain-encrypt server {:password password :backup-key backup}))
    (sfs/spit-bytes! (fs/path dir "longterm.prv.bytes")
                     (tempel/encrypt-with-symmetric-key
                      (.getEncoded (.getPrivate signing)) server))
    (sfs/spit-edn! (fs/path dir "longterm.pub") pub)
    {:pin (:b64 pub) :backup backup}))

(defn- check-saved-password [key-type]
  (fs/with-temp-dir [dir]
    (let [{:keys [pin]} (stage! dir key-type)
          password (fs/path dir "password.bytes")
          public (fs/path dir "longterm.pub")
          original (sfs/slurp-edn public)
          [_ other] (identity-pair key-type)]
      (is (true? (recovery/verify! dir pin)))
      (testing "the reference key must come from outside the backup"
        (is (thrown-with-msg? Exception #"trusted" (recovery/verify! dir (:b64 other)))))
      (testing "an intact public file alone cannot prove control of the signing key"
        (sfs/spit-edn! public other)
        (is (thrown-with-msg? Exception #"does not match|did not verify" (recovery/verify! dir (:b64 other)))))
      (testing "a trusted pin cannot authorize unknown or inconsistent key metadata"
        (doseq [bad [(assoc original :public-key-type "unknown")
                     (assoc original :hex "00")]]
          (sfs/spit-edn! public bad)
          (is (thrown? clojure.lang.ExceptionInfo (recovery/verify! dir pin))))
        (sfs/spit-edn! public original))
      (testing "a 32-byte but unrelated password cannot be resealed"
        (sfs/spit-bytes! password (byte-array 32))
        (is (thrown-with-msg? Exception #"cannot unlock" (recovery/verify! dir pin))))
      (testing "neither missing file is recreated"
        (fs/delete password)
        (is (thrown-with-msg? Exception #"password.bytes" (recovery/verify! dir pin)))
        (is (not (fs/exists? password)))
        (let [kc (fs/path dir "bailey-keychain.encrypted")]
          (fs/delete kc)
          (is (thrown-with-msg? Exception #"bailey-keychain" (recovery/verify! dir pin)))
          (is (not (fs/exists? kc))))))))

(deftest verify-before-install
  (doseq [key-type ["ed25519" "ecdsa-p384"]]
    (testing key-type (check-saved-password key-type))))

(defn- check-offline-key [key-type]
  (fs/with-temp-dir [dir]
    (let [{:keys [pin backup]} (stage! dir key-type)
          kc-file "bailey-keychain.encrypted"
          encrypted (sfs/slurp-bytes (fs/path dir kc-file))
          pub-path (fs/path dir "backup_pub.key")
          original-pub (sfs/slurp-bytes pub-path)
          stage (fs/create-dir (fs/path dir "stage") {:posix-file-permissions "rwx------"})
          admin (str (random-uuid))
          restore! #(recovery/recover-offline! dir stage pin (.toCharArray ^String %))]
      (fs/delete (fs/path dir "password.bytes"))
      (sfs/spit-bytes! (fs/path dir "OFFLINE_backup_keychain.enc")
                       (tempel/keychain-encrypt backup {:password admin}))
      (is (thrown-with-msg? Exception #"password.bytes" (restore! admin)))
      (is (empty? (fs/list-dir stage)))
      (sfs/spit-bytes! (fs/path stage "password.bytes") (byte-array 32 (byte 7)))
      (is (thrown-with-msg? Exception #"admin password" (restore! "incorrect")))
      (sfs/spit-bytes! pub-path (tempel/keychain-freeze-public (tempel/keychain {})))
      (is (thrown-with-msg? Exception #"backup public key" (restore! admin)))
      (is (= ["password.bytes"] (mapv fs/file-name (fs/list-dir stage))))
      (sfs/spit-bytes! pub-path original-pub)
      (restore! admin)
      (is (recovery/verify! stage pin))
      (is (thrown-with-msg? Exception #"overwrite" (restore! admin)))
      (is (java.util.Arrays/equals ^bytes encrypted ^bytes (sfs/slurp-bytes (fs/path dir kc-file))))
      (is (not (fs/exists? (fs/path stage "OFFLINE_backup_keychain.enc"))))
      (let [updated (sfs/slurp-bytes (fs/path stage kc-file))]
        (is (nil? (tempel/keychain-decrypt updated {:password (byte-array 32 (byte 42))})))
        (is (some? (tempel/keychain-decrypt updated {:backup-key backup})))))))

(deftest offline-recovery-preserves-the-source-and-its-recovery-key
  (doseq [key-type ["ed25519" "ecdsa-p384"]]
    (testing key-type (check-offline-key key-type))))

(ns roughtime-server.recovery-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.sign :as sign]
            [roughtime-server.recovery :as recovery]
            [sturdy.fs :as sfs]
            [taoensso.tempel :as tempel]))

(defn- public-key [kp]
  (sign/format-public-key (.getPublic kp)))

(defn- stage! [dir]
  (let [password (byte-array 32 (byte 42))
        backup (tempel/keychain {})
        server (tempel/keychain {})
        signing (sign/gen-ed25519-kp)
        pub (public-key signing)]
    (sfs/spit-bytes! (fs/path dir "password.bytes") password)
    (sfs/spit-bytes! (fs/path dir "backup_pub.key") (tempel/keychain-freeze-public backup))
    (sfs/spit-bytes! (fs/path dir "bailey-keychain.encrypted")
                     (tempel/keychain-encrypt server {:password password :backup-key backup}))
    (sfs/spit-bytes! (fs/path dir "longterm.prv.bytes")
                     (tempel/encrypt-with-symmetric-key
                      (sign/private-key->pkcs8 (.getPrivate signing)) server))
    (sfs/spit-edn! (fs/path dir "longterm.pub") pub)
    {:pin (:b64 pub) :backup backup}))

(deftest verify-before-install
  (fs/with-temp-dir [dir]
    (let [{:keys [pin]} (stage! dir)
          password (fs/path dir "password.bytes")
          public (fs/path dir "longterm.pub")
          other (public-key (sign/gen-ed25519-kp))]
      (is (true? (recovery/verify! dir pin)))
      (testing "the reference key must come from outside the backup"
        (is (thrown-with-msg? Exception #"trusted" (recovery/verify! dir (:b64 other)))))
      (testing "an intact public file alone cannot prove control of the signing key"
        (sfs/spit-edn! public other)
        (is (thrown-with-msg? Exception #"does not match" (recovery/verify! dir (:b64 other))))
        (sfs/spit-edn! public {:b64 pin}))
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

(deftest offline-recovery-preserves-the-source-and-its-recovery-key
  (fs/with-temp-dir [dir]
    (let [{:keys [pin backup]} (stage! dir)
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

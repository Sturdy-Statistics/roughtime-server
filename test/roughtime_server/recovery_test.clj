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

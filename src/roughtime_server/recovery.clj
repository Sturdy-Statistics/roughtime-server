(ns roughtime-server.recovery
  "Offline operations on staged files. Never initialize Bailey here. Its
  initialization can create a keychain if the original is missing."
  (:require [babashka.fs :as fs]
            [bailey.util :refer [zero-byte-array]]
            [roughtime-protocol.sign :as ed]
            [roughtime-server.keys :as keys]
            [sturdy.fs :as sfs]
            [taoensso.tempel :as tempel]))

(defn- fail! [message]
  (throw (ex-info message {::report true})))

(defn- input [dir file]
  (let [path (fs/path dir file)]
    (when-not (fs/regular-file? path {:nofollow-links true})
      (fail! (str "Missing or unsafe recovery file " file)))
    path))

(defn- with-password [stage f]
  (let [path (input stage "password.bytes")]
    (when-not (= 32 (fs/size path))
      (fail! "The staged server password must contain exactly 32 bytes"))
    (let [pw (sfs/slurp-bytes path)]
      (try (f pw)
           (finally (zero-byte-array pw))))))

(defn- read-identity [dir expected-key]
  (let [public (input dir "longterm.pub")]
    (when-not (and (seq expected-key) (= expected-key (:b64 (sfs/slurp-edn public))))
      (fail! "longterm.pub differs from the original trusted Roughtime public key"))
    {:backup-pub (tempel/keychain-thaw-public (sfs/slurp-bytes (input dir "backup_pub.key")))
     :encrypted-key (sfs/slurp-bytes (input dir "longterm.prv.bytes"))
     :encrypted-keychain (sfs/slurp-bytes (input dir "bailey-keychain.encrypted"))}))

(defn- verify-identity! [{:keys [encrypted-key encrypted-keychain]} password expected-key]
  (let [kc (or (tempel/keychain-decrypt encrypted-keychain {:password password})
               (fail! "The staged password cannot unlock the Bailey keychain"))
        pkcs8 (tempel/decrypt-with-symmetric-key encrypted-key kc)]
    (try
      (keys/mint-verified-certificate (ed/pkcs8->private-key pkcs8) expected-key 60)
      true
      (finally (zero-byte-array pkcs8)))))

(defn verify! [stage expected-key]
  (let [identity (read-identity stage expected-key)]
    (with-password stage #(verify-identity! identity % expected-key))))

(def ^:private output-names
  ["backup_pub.key" "longterm.pub" "longterm.prv.bytes" "bailey-keychain.encrypted"])

(defn- unlock-offline [dir identity admin-password]
  (let [offline (sfs/slurp-bytes (input dir "OFFLINE_backup_keychain.enc"))
        backup (or (tempel/keychain-decrypt offline {:password admin-password})
                   (fail! "Check the admin password and offline backup keychain"))
        public (tempel/keychain-thaw-public (tempel/keychain-freeze-public backup))]
    (when-not (= public (:backup-pub identity))
      (fail! "The backup public key does not match the offline keychain"))
    (or (tempel/keychain-decrypt (:encrypted-keychain identity) {:backup-key backup})
        (fail! "The offline key cannot unlock this Bailey keychain"))))

(defn recover-offline!
  "Recover into a private staging directory containing a separately supplied
  password.bytes. Never change the original backup or copy the offline key."
  [dir stage expected-key admin-password]
  (when-not (and (fs/directory? stage {:nofollow-links true})
                 (= "rwx------" (fs/posix->str (fs/posix-file-permissions stage))))
    (fail! "Create a private staging directory with permissions 0700"))
  (doseq [file output-names]
    (when (fs/exists? (fs/path stage file) {:nofollow-links true})
      (fail! (str "Refusing to overwrite " file))))
  (with-password stage
    (fn [password]
      (let [identity (read-identity dir expected-key)
            kc (unlock-offline dir identity admin-password)
            ;; Use Bailey's keychain format, retaining the original recovery
            ;; recipient and every key needed to read existing ciphertext.
            updated (tempel/keychain-encrypt kc {:password password
                                                 :backup-key (:backup-pub identity)
                                                 :pbkdf-nwf :ref-1000-msecs})]
        (fs/with-temp-dir [pending {:dir stage}]
          (doseq [file ["backup_pub.key" "longterm.pub" "longterm.prv.bytes"]]
            (fs/copy (input dir file) (fs/path pending file)))
          (sfs/spit-bytes! (fs/path pending "bailey-keychain.encrypted")
                           updated {:perms "rw-------"})
          ;; Check the actual bytes before publishing any of them. Hard links
          ;; prevent collisions from replacing files in a concurrent restore.
          (verify-identity! (read-identity pending expected-key) password expected-key)
          (doseq [file output-names]
            (fs/create-link (fs/path stage file) (fs/path pending file))))))))

(defn- read-admin-password []
  ;; Same input conventions as Bailey provisioning. Never put a password
  ;; in command arguments, which are visible in process listings.
  (or (some-> (System/getenv "TEMPEL_ADMIN_PASSWORD") .toCharArray)
      (when-let [console (System/console)]
        (.readPassword console "Admin backup password: " (object-array 0)))
      (fail! "Use an interactive terminal to enter the admin backup password")))

(defn -main [& args]
  (try
    (case [(first args) (count args)]
      ["verify" 3] (apply verify! (rest args))
      ["recover-offline" 4]
      (let [[_ dir stage expected-key] args
            ^chars admin-password (read-admin-password)]
        (try (recover-offline! dir stage expected-key admin-password)
             (finally (java.util.Arrays/fill admin-password (char 0)))))
      (fail! (str "Usage: clojure -M:recovery verify STAGE EXPECTED_PUBKEY\n"
                  "       clojure -M:recovery recover-offline BACKUP STAGE EXPECTED_PUBKEY")))
    (println "Verified the original Roughtime signing identity.")
    (catch Exception ex
      ;; Never print secret arguments or data carried by a library exception.
      (binding [*out* *err*]
        (println (if (::report (ex-data ex)) (ex-message ex)
                     "Recovery failed. Check the key files and credentials.")))
      (System/exit 1))))

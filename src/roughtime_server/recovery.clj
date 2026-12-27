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

(defn -main [& args]
  (try
    (case [(first args) (count args)]
      ["verify" 3] (apply verify! (rest args))
      (fail! "Usage: clojure -M:recovery verify STAGE EXPECTED_PUBKEY"))
    (println "Verified the original Roughtime signing identity.")
    (catch Exception ex
      ;; Never print secret arguments or data carried by a library exception.
      (binding [*out* *err*]
        (println (if (::report (ex-data ex)) (ex-message ex)
                     "Recovery failed. Check the key files and credentials.")))
      (System/exit 1))))

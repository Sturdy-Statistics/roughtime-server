(ns roughtime-server.keys
  (:require
   [clojure.pprint :refer [pprint]]
   ;;
   [babashka.fs :as fs]
   [sturdy.fs :as sfs]
   ;;
   [roughtime-protocol.sign :as ed]
   [roughtime-protocol.p384 :as p384]
   [roughtime-protocol.cert :as cert]
   [roughtime-protocol.compat :as compat]
   [roughtime-protocol.config :as protocol-config]
   [roughtime-protocol.server :as server]
   [roughtime-protocol.srv :as srv]
   [roughtime-protocol.util :as util]
   ;;
   [roughtime-server.config :as config]
   ;;
   [bailey.core :as bailey]
   [bailey.util :refer [zero-byte-array]]
   [taoensso.telemere :as t])
  (:import
   (java.security KeyPair PrivateKey)))

(set! *warn-on-reflection* true)

(defn- longterm-path []
  (-> (config/artifacts-dir)
      (fs/path "longterm.prv.bytes")
      fs/absolutize))

(defn- public-lt-path []
  (-> (config/artifacts-dir)
      (fs/path "longterm.pub")
      fs/absolutize))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; Long-term signing identity

(defn- write-longterm!
  [path ^KeyPair lt!!]
  (let [^PrivateKey lt-prv!! (.getPrivate lt!!)
        ^bytes      pkcs8!!  (.getEncoded lt-prv!!)]
   (try
     (let [^bytes lt-e (bailey/encrypt pkcs8!!)]
       (sfs/spit-bytes! path lt-e {:atomic? true
                                   :perms   "rw-------"}))
     (finally
       (zero-byte-array pkcs8!!)))))

(defn- check-identity-files! [paths provision?]
  (doseq [p paths]
    (if provision?
      (when (fs/exists? p {:nofollow-links true})
        (throw (ex-info "Refusing to overwrite existing identity material" {:path (str p)})))
      (when-not (fs/regular-file? p)
        (throw (ex-info "Missing identity file. Restore it from backup or explicitly provision a new server."
                        {:path (str p)}))))))

(defn read-longterm-public-key []
  (sfs/slurp-edn (public-lt-path)))

(defn- stored-key-type [public]
  ;; Existing Ed25519 public files contain only :hex and :b64.
  (get public :public-key-type "ed25519"))

(defn- configured-public-key []
  (let [public (read-longterm-public-key)]
    (when-not (= (config/key-type) (stored-key-type public))
      (throw (ex-info "--key-type does not match longterm.pub" {})))
    public))

(defn check-startup-identity! [provision?]
  ;; Bailey creates a keychain during initialization if its file is missing.
  (check-identity-files! [(longterm-path) (public-lt-path) (config/bailey-keychain-path)]
                         provision?)
  (when-not provision? (configured-public-key)))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; new certificate

(defn- check-selector [raw cert-map]
  (when-not (util/bytes= (srv/srv-value raw) (:srv cert-map))
    (throw (ex-info "SRV does not match longterm.pub" {})))
  cert-map)

(defn mint-verified-certificate
  "Bind an Ed25519 delegation and SRV selector to the expected public key."
  [lt!! expected-public-key expires-in-seconds]
  (let [raw (util/b64->bytes expected-public-key)
        pub (ed/raw-pub32->public-key raw)
        version protocol-config/fiducial-version
        cert-map (server/mint-new-certificate-map
                  lt!!
                  {:expires-in-seconds expires-in-seconds})]
    (when-not (cert/verify-cert? (get cert-map version) pub {:version version})
      (throw (ex-info "Long-term signing key does not match longterm.pub" {})))
    (check-selector raw cert-map)))

(defn mint-from-pkcs8
  "Verify a decrypted identity at startup, renewal or recovery.
   The caller clears the PKCS#8 bytes in a finally block."
  [pkcs8 {:keys [b64 hex] :as public} expires-in-seconds]
  (when (and (contains? public :hex)
             (not= hex (util/bytes->hex-string (util/b64->bytes b64))))
    (throw (ex-info "The hex and Base64 keys in longterm.pub disagree" {})))
  (case (stored-key-type public)
    "ed25519"
    (mint-verified-certificate (ed/pkcs8->private-key pkcs8) b64 expires-in-seconds)

    "ecdsa-p384"
    (let [raw (util/b64->bytes b64)
          pair (KeyPair. (p384/decode-public-key raw) (p384/pkcs8->private-key pkcs8))]
      ;; The protocol verifies the delegation against this pair's public key.
      (check-selector raw (server/mint-p384-certificate-map
                           pair {:expires-in-seconds expires-in-seconds})))

    (throw (ex-info "Unknown public-key-type in longterm.pub" {}))))

(defn mint-certificate [expires-in-seconds]
  (check-identity-files! [(longterm-path) (public-lt-path)] false)
  (let [public (configured-public-key)
        pkcs8 (bailey/decrypt (sfs/slurp-bytes (longterm-path)))]
    (try
      (let [cert-map (mint-from-pkcs8 pkcs8 public expires-in-seconds)]
        (t/log! {:level :info :id ::new-certificate :msg "minted new certificate"})
        cert-map)
      (finally (zero-byte-array pkcs8)))))

(defn check-cert-expiration
  "Read the delegation belonging to the active signing identity."
  [cert-map]
  (let [version (case (get cert-map :algorithm :ed25519)
                  :ed25519 protocol-config/fiducial-version
                  :ecdsa-p384 compat/p384-version)
        certificate (get cert-map version)]
    (when-not (bytes? certificate)
      (throw (ex-info "Missing online certificate" {:version version})))
    (cert/check-cert-expiration certificate {:version version})))

(defn make-secrets []
  (check-identity-files! [(longterm-path) (public-lt-path)] true)
  (let [[^KeyPair lt public]
        (case (config/key-type)
          "ed25519" (let [pair (ed/gen-ed25519-kp)]
                      [pair (ed/format-public-key (.getPublic pair))])
          "ecdsa-p384" (let [pair (p384/gen-key-pair)
                             raw (p384/encode-public-key (.getPublic pair))]
                         [pair {:public-key-type "ecdsa-p384"
                                :b64 (util/bytes->b64 raw)
                                :hex (util/bytes->hex-string raw)}]))]
    ;; Publish complete files without replacing either name, even if two
    ;; provisioning commands race. A partial pair requires manual recovery.
    (fs/with-temp-dir [dir {:dir (config/artifacts-dir)}]
      (let [private-file (fs/path dir "longterm.prv.bytes")
            public-file (fs/path dir "longterm.pub")]
        (write-longterm! private-file lt)
        (sfs/spit-string! public-file (with-out-str (pprint public)))
        (fs/create-link (longterm-path) private-file)
        (fs/create-link (public-lt-path) public-file)))
    (println "Created a long-term signing identity with this public key")
    (pprint public)))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; One-time provisioning of the recovery keypair

(defn make-backup-key
  [{:keys [secrets-dir resources-dir] :or {resources-dir "resources"} :as opts}]
  ;; Bailey 0.0.8 checks only the offline file, which is removed at cleanup.
  (check-identity-files! [(fs/path resources-dir config/backup-public-resource)
                          (fs/path secrets-dir "OFFLINE_backup_keychain.enc")]
                         true)
  (bailey/generate-backup-keys! (assoc opts :force? false)))

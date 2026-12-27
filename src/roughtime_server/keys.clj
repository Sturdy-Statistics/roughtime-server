(ns roughtime-server.keys
  (:require
   [clojure.pprint :refer [pprint]]
   ;;
   [babashka.fs :as fs]
   [sturdy.fs :as sfs]
   ;;
   [roughtime-protocol.sign :as ed]
   [roughtime-protocol.cert :as cert]
   [roughtime-protocol.config :as protocol-config]
   [roughtime-protocol.endian :as endian]
   [roughtime-protocol.server :as server]
   [roughtime-protocol.srv :as srv]
   [roughtime-protocol.time :as time]
   [roughtime-protocol.tlv :as tlv]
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
;;; longterm ed25519 keypair file

(defn- write-longterm!
  [path ^KeyPair lt!!]
  (let [^PrivateKey lt-prv!! (.getPrivate lt!!)
        ^bytes      pkcs8!!  (ed/private-key->pkcs8 lt-prv!!)]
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

(defn check-startup-identity! [provision?]
  ;; Bailey creates a keychain during initialization if its file is missing.
  (check-identity-files! [(longterm-path) (public-lt-path) (config/bailey-keychain-path)]
                         provision?))

(defn- read-longterm!!
  []
  (check-identity-files! [(longterm-path) (public-lt-path)] false)
  (let [lt-e     (sfs/slurp-bytes (longterm-path))
        lt-prv!! (bailey/decrypt lt-e)]
    (try
      (ed/pkcs8->private-key lt-prv!!)
      (finally
        (zero-byte-array lt-prv!!)))))

(defn read-longterm-public-key
  []
  (-> (public-lt-path)
      sfs/slurp-edn))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; new certificate

(defn- delegation [certificate]
  (-> certificate tlv/decode-rt-message (get "DELE") tlv/decode-rt-message))

(defn with-validity
  "Cache the common signing window of a freshly minted certificate map.
  Google and MJD preserve microseconds. Modern IETF drafts use whole seconds."
  [cert-map]
  (let [google (delegation (get cert-map 0))
        ietf (delegation (get cert-map protocol-config/fiducial-version))
        micros (fn [dele tag] (long (endian/uint64-le->bigint (get dele tag))))
        start (max (micros google "MINT") (* 1000000 (micros ietf "MINT")))
        end (min (micros google "MAXT") (* 1000000 (micros ietf "MAXT")))]
    (when-not (< start end)
      (throw (ex-info "No common online certificate validity interval" {})))
    (assoc cert-map :validity-micros [start end])))

(defn mint-verified-certificate
  "Bind both the delegation and the SRV selector to the configured long-term key."
  [lt!! expected-public-key expires-in-seconds]
  (let [raw (util/b64->bytes expected-public-key)
        pub (ed/raw-pub32->public-key raw)
        version protocol-config/fiducial-version
        cert-map (server/mint-new-certificate-map
                  lt!!
                  {:expires-in-seconds expires-in-seconds})]
    (when-not (cert/verify-cert? (get cert-map version) pub {:version version})
      (throw (ex-info "Long-term signing key does not match longterm.pub" {})))
    (let [expected (srv/srv-value raw)]
      (if (contains? cert-map :srv)
        (do
          (when-not (util/bytes= expected (:srv cert-map))
            (throw (ex-info "SRV does not match longterm.pub" {})))
          (with-validity cert-map))
        ;; Protocol 0.2.1 neither supplies nor checks SRV.
        (with-validity (assoc cert-map :srv expected ::legacy-srv? true))))))

(defn mint-certificate [expires-in-seconds]
  (let [cert-map (mint-verified-certificate (read-longterm!!)
                                            (:b64 (read-longterm-public-key))
                                            expires-in-seconds)]
    (t/log! {:level :info
             :id ::new-certificate
             :msg "minted new certificate"})
    cert-map))

(defn- legacy-expiration [certificate]
  ;; Protocol 0.2.0 and 0.2.1 leave MAXT as bytes. Their fiducial version
  ;; encodes Unix seconds. Remove this path once the versioned API is pinned.
  (let [exp (-> certificate delegation (get "MAXT") endian/uint64-le->bigint)
        now (util/now-seconds)]
    {:now now :exp exp :expires-in (time/format-duration (- exp now))}))

(defn check-cert-expiration
  "All delegations minted together share an expiry. Read the fiducial version."
  [cert-map]
  (let [version protocol-config/fiducial-version
        certificate (get cert-map version)]
    (when-not (bytes? certificate)
      (throw (ex-info "Missing online certificate" {:version version})))
    (try
      (cert/check-cert-expiration certificate {:version version})
      (catch clojure.lang.ArityException _
        (legacy-expiration certificate)))))

(defn make-secrets []
  (check-identity-files! [(longterm-path) (public-lt-path)] true)
  (let [^KeyPair lt (ed/gen-ed25519-kp)
        public (ed/format-public-key (.getPublic lt))]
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

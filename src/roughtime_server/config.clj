(ns roughtime-server.config
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as fs]
   [clojure.string :as str]))

(def receive-buffer-size 4096)
(def ietf-header-size 12)
(def min-packet-size 1024)

(def ^:private min-message-limit (- min-packet-size ietf-header-size))
;; A full read may be truncated. Reserve one aligned word beyond the largest packet.
(def ^:private max-message-limit (- receive-buffer-size ietf-header-size 4))

(def ^:private defaults
  { ;; server
   :port           2002
   :host           "127.0.0.1"
   :key-type       "ed25519"
   ;; workers
   :num-workers      2
   :max-batch-size 256
   :flush-ms       100
   ;; size policy
   :min-msg-size  min-message-limit
   :max-msg-size  2048
   ;; queues
   :request-queue-depth  16384  ;; individual datagrams
   :batch-queue-depth      128  ;; request batches
   :response-queue-depth    64  ;; completed batches
   :stats-queue-depth     1024  ;; timing samples
   :udp-buffer-size-mb      20
   ;; paths
   :log-path        "logs/roughtime-server.log"
   :tpm-secrets-dir "secrets"
   :artifacts-dir   "artifacts"})

(defn- pos-long? [x] (and (integer? x) (pos? x)))

(defn- text-value? [s]
  ;; A missing keyword-style value can consume the next option. Allow IPv6 ::1.
  (and (string? s) (not (str/blank? s)) (not (re-find #"^(-\D|:[^:])" s))))

(defn- option-error! [{:keys [option cause msg]}]
  (throw (ex-info (cond
                    (= option :port) "--port must be an integer from 1 to 65535"
                    (= cause :coerce) (str "Missing or invalid value for --" (name option))
                    (= cause :restrict) (str "Unknown option --" (name option))
                    :else msg)
                  {:option option})))

(def ^:private spec
  {:exec-args defaults
   :restrict true
   :error-fn option-error!
   :spec
   {;; server
    :help            {:coerce :boolean :desc "Show this help and exit" :alias :h}
    :port            {:coerce :long   :desc "UDP port (1 to 65535)" :alias :p :validate #(<= 1 % 65535)}
    :host            {:coerce :string :desc "UDP bind address" :validate text-value?}
    :key-type        {:coerce :string :desc "Signing identity (ed25519 or experimental ecdsa-p384)"
                      :collect (fn [previous value]
                                 (when (some? previous)
                                   (throw (ex-info "Supply --key-type only once" {})))
                                 value)
                      :validate #{"ed25519" "ecdsa-p384"}}
    :provision-identity {:coerce :boolean :desc "Create a new signing identity once and exit"}
    ;; workers
    :num-workers     {:coerce :long   :desc "Number of Worker Threads"     :validate pos-long?}
    :max-batch-size  {:coerce :long   :desc "Requests per batch (1 to 1024)" :validate pos-long?}
    :flush-ms        {:coerce :long   :desc "Batch wait from first request (ms)" :validate pos-long?}
    ;; size policy
    :min-msg-size    {:coerce :long   :desc "Minimum message bytes without header (aligned, at least 1012)" :validate pos-long?}
    :max-msg-size    {:coerce :long   :desc "Maximum message bytes without header (aligned, at most 4080)" :validate pos-long?}
    ;; queues
    :request-queue-depth  {:coerce :long :desc "Queued datagrams before batching" :validate pos-long?}
    :batch-queue-depth    {:coerce :long :desc "Request batches awaiting workers" :validate pos-long?}
    :response-queue-depth {:coerce :long :desc "Reply batches awaiting the sender" :validate pos-long?}
    :stats-queue-depth    {:coerce :long :desc "Queued timing samples" :validate pos-long?}
    ;;
    :udp-buffer-size-mb   {:coerce :long :desc "UDP socket buffer size"    :validate pos-long?}
    ;; paths
    :log-path        {:coerce :string :validate text-value? :desc "Server log path"}
    :tpm-secrets-dir {:coerce :string :validate text-value? :desc "Directory with password.bytes ($CREDENTIALS_DIRECTORY in production)"}
    :artifacts-dir   {:coerce :string :validate text-value? :desc "Directory for server artifacts"}}})

(defn usage []
  (str "clojure -M:run [options]\n\n"
       (cli/format-opts (assoc spec :order (sort (keys (:spec spec)))))))

;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; State and public API

(defonce ^:private config* (atom nil))

(defn config
  "Return the full, merged config map."
  []
  @config*)

(defn require-config
  []
  (or (config)
      (throw (ex-info "config not initialized"
                      {:hint "Call (config/load! args)"}))))

(defn- size-error [{:keys [min-msg-size max-msg-size max-batch-size]}]
  (cond
    (< min-msg-size min-message-limit)
    (str "--min-msg-size must be at least " min-message-limit " bytes")
    (> max-msg-size max-message-limit)
    (str "--max-msg-size must be at most " max-message-limit
         " bytes to leave room for the IETF header and detect truncation")
    (> min-msg-size max-msg-size)
    "--min-msg-size must not exceed --max-msg-size"
    (not (zero? (mod min-msg-size 4)))
    "--min-msg-size must be a multiple of 4 bytes"
    (not (zero? (mod max-msg-size 4)))
    "--max-msg-size must be a multiple of 4 bytes"
    ;; The next Google proof level would grow a 1000-byte reply to 1064 bytes.
    (> max-batch-size 1024)
    "--max-batch-size must be at most 1024 to fit Google replies into minimum-size requests"))

(defn- expand-arg [arg]
  ;; babashka.cli splits on every '=' and treats --provision-identity= as true.
  (let [[flag value :as parts] (if (str/starts-with? arg "--") (str/split arg #"=" 2) [arg])]
    (when (and value (not (text-value? value)))
      (throw (ex-info (str "Missing or invalid value for " flag) {})))
    ;; The parser exempts its own namespace from :restrict.
    (when (re-find #"^(--?|:)babashka\.cli/" flag)
      (throw (ex-info (str "Unknown option " flag) {})))
    ;; Automatic negation would turn --no-artifacts-dir into the path "false".
    (when-let [[_ option] (re-matches #"(?:--|:)no-(.*)" flag)]
      (when-not (= :boolean (get-in spec [:spec (keyword option) :coerce]))
        (throw (ex-info (str "Unknown option " flag) {}))))
    parts))

(defn parse!
  "Return validated options or throw ExceptionInfo before starting the server."
  [argv]
  (let [{:keys [opts args]} (cli/parse-args (mapcat expand-arg argv) spec)]
    (when (seq args)
      (throw (ex-info (str "Unexpected argument " (first args)) {:args args})))
    (when-let [error (size-error opts)]
      (throw (ex-info error {})))
    opts))

(defn load!
  "Merge defaults and set the live config.
   Call this once from -main: (config/load! *command-line-args*)."
  ([]
   (load! nil))
  ([argv]
   (let [merged (parse! argv)]
     (when-not (:help merged)
       (reset! config* merged))
     merged)))

;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; accessors

(defn- cfg-get [k]
  (require-config)
  (get (config) k))

(defn port []           (cfg-get :port))
(defn host []           (cfg-get :host))
(defn key-type []       (get (require-config) :key-type (:key-type defaults)))

(defn num-workers []    (cfg-get :num-workers))
(defn max-batch-size [] (cfg-get :max-batch-size))
(defn flush-ms []       (cfg-get :flush-ms))

(defn min-msg-size []   (cfg-get :min-msg-size))
(defn max-msg-size []   (cfg-get :max-msg-size))

(defn request-queue-depth []  (cfg-get :request-queue-depth))
(defn batch-queue-depth []    (cfg-get :batch-queue-depth))
(defn response-queue-depth [] (cfg-get :response-queue-depth))
(defn stats-queue-depth []    (cfg-get :stats-queue-depth))
(defn udp-buffer-size-mb []   (cfg-get :udp-buffer-size-mb))

(defn log-path []       (cfg-get :log-path))
(defn artifacts-dir []  (cfg-get :artifacts-dir))

;;; other

(defn tpm-password-path []
  (-> (cfg-get :tpm-secrets-dir)
      (fs/path "password.bytes")
      (fs/absolutize)
      str))

;; Bailey loads this resource from the classpath, including inside the JAR.
(def backup-public-resource "tempel_server_keys/backup_pub.key")

(defn bailey-keychain-path []
  (-> (artifacts-dir)
      (fs/path "bailey-keychain.encrypted")
      (fs/absolutize)
      str))

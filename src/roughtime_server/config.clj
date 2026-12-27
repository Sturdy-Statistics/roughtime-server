(ns roughtime-server.config
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as fs]
   [taoensso.telemere :as t]))

(def ^:private defaults
  { ;; server
   :port           2002
   :host           "127.0.0.1"
   ;; workers
   :num-workers      2
   :max-batch-size 256
   :flush-ms       100
   ;; size policy
   :min-msg-size  1012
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

(defn usage
  [spec]
  (cli/format-opts (merge spec {:order (vec (keys (:spec spec)))})))

(defn- pos-long? [x] (and (integer? x) (pos? x)))

(def ^:private spec
  {:spec
   {;; server
    :port            {:coerce :long   :desc "UDP port" :alias :p :validate pos-long?}
    :host            {:coerce :string :desc "HTTP hostname"}
    :provision-identity {:coerce :boolean :desc "Create a new signing identity once and exit"}
    ;; workers
    :num-workers     {:coerce :long   :desc "Number of Worker Threads"     :validate pos-long?}
    :max-batch-size  {:coerce :long   :desc "Max Batch Size for Responses" :validate pos-long?}
    :flush-ms        {:coerce :long   :desc "Batch wait from first request (ms)" :validate pos-long?}
    ;; size policy
    :min-msg-size    {:coerce :long   :desc "Minimum size for RT *Message*" :validate pos-long?}
    :max-msg-size    {:coerce :long   :desc "Maximum size for RT *Message*" :validate pos-long?}
    ;; queues
    :request-queue-depth  {:coerce :long :desc "Queued datagrams before batching" :validate pos-long?}
    :batch-queue-depth    {:coerce :long :desc "Request batches awaiting workers" :validate pos-long?}
    :response-queue-depth {:coerce :long :desc "Reply batches awaiting the sender" :validate pos-long?}
    :stats-queue-depth    {:coerce :long :desc "Queued timing samples" :validate pos-long?}
    ;;
    :udp-buffer-size-mb   {:coerce :long :desc "UDP socket buffer size"    :validate pos-long?}
    ;; paths
    :log-path        {:coerce :string :desc "Server log path"}
    :tpm-secrets-dir {:coerce :string :desc "Path to dir with secrets ($CREDENTIALS_DIRECTORY in prod)"}
    :artifacts-dir   {:coerce :string :desc "Path to dir for server artifacts"}}})

(defn- print-errors! [errors]
  (binding [*out* *err*]
    (doseq [e errors] (println e)))
  (println (usage spec))
  (t/stop-handlers!)
  (flush)
  (Thread/sleep 10)
  (System/exit 1))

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

(defn parse!
  "Parse argv with babashka.cli, apply defaults & validation, and return
  the final opts map."
  [argv]
  (let [{:keys [opts errors]} (cli/parse-args argv
                                              {:spec (:spec spec)
                                               :exec-args defaults})]
    (when (seq errors)
      (print-errors! errors))

    (when (or (:help opts) (:h opts))
      (println (usage spec))
      (t/stop-handlers!)
      (System/exit 0))

    opts))

(defn load!
  "Merge defaults and set the live config.
   Call this once from -main: (config/load! *command-line-args*)."
  ([]
   (load! nil))
  ([argv]
   (let [merged (parse! argv)]
     (reset! config* merged)
     merged)))

;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; accessors

(defn- cfg-get [k]
  (require-config)
  (get (config) k))

(defn port []           (cfg-get :port))
(defn host []           (cfg-get :host))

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

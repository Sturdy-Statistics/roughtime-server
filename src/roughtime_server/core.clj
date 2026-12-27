(ns roughtime-server.core
  (:require
   [clojure.java.io :as io]
   [clojure.stacktrace :refer [print-stack-trace]]
   [clojure.core.async :as a]
   ;;
   [roughtime-protocol.server :as s]
   [roughtime-protocol.request :as request]
   [roughtime-protocol.util :as util]
   ;;
   [roughtime-server.config :as config]
   [roughtime-server.keys :as keys :refer [mint-certificate
                                  check-cert-expiration
                                  read-longterm-public-key]]
   ;;
   [roughtime-server.server-udp :as server]
   [roughtime-server.batcher    :as batcher]
   [roughtime-server.worker     :as worker]
   [roughtime-server.sender     :as sender]
   [roughtime-server.stats      :as stats]
   [roughtime-server.schedules  :as sch]
   [roughtime-server.supervision :as supervision]
   ;;
   [babashka.fs :as fs]
   [sturdy.fs :as sfs]
   [bailey.core :as bailey]
   ;;
   [taoensso.telemere :as t])
  (:gen-class))

(set! *warn-on-reflection* true)

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; Logging

(defn init-logging! [log-path]
  ;; remove default log handler
  (doseq [h (keys (t/get-handlers))] (t/remove-handler! h))

  ;; console as edn
  (t/add-handler! :my-console-handler
                  (t/handler:console {:output-fn (t/pr-signal-fn {:pr-fn :edn})}))

  ;; file as edn
  (t/add-handler! :my-file-handler
                  (t/handler:file {:output-fn (t/pr-signal-fn {:pr-fn :edn})
                                   :path log-path
                                   :interval :monthly
                                   :max-file-size (* 1024 1024 4)
                                   :max-num-parts 8
                                   :max-num-intervals 6
                                   :gzip-archives? false}))

  (t/set-min-level! :info)              ; global
  (t/set-min-level! :log "taoensso.*" :warn)
  (t/set-min-level! :log "org.eclipse.jetty.*" :warn)
  (t/set-min-level! :slf4j "org.eclipse.jetty.*" :warn))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; crypto

(defn- require-credential! []
  (let [path (config/tpm-password-path)]
    (when-not (and (fs/regular-file? path) (fs/readable? path))
      (throw (ex-info (str "Missing or unreadable server credential: " path
                           ". Check --tpm-secrets-dir and the systemd credential or local setup.")
                      {:path path})))
    (sfs/ensure-400 path)))

(defn read-server-password!! []
  (sfs/slurp-bytes (require-credential!)))

(defn rotate-bailey! [_time]
  (bailey/rotate-keys! read-server-password!!)
  (t/log! {:msg "Server keys rotated successfully"}))

(defn- init-bailey! []
  (let [provision? (:provision-identity (config/config))
        resource config/backup-public-resource]
    (keys/check-startup-identity! provision?)
    (when-not (io/resource resource)
      (throw (ex-info (str "Missing backup public key on the classpath: " resource ". "
                           (if provision?
                             "Complete backup key setup before provisioning a new identity."
                             "Restore the original backup public key under resources/ and rebuild the JAR if applicable."))
                      {:resource resource})))
    ;; Bailey wraps errors raised by its password callback. Check the path
    ;; first so the startup error identifies the operator's missing input.
    (let [path (require-credential!)]
      ;; New credentials must be compatible with the recovery tools. Older
      ;; installations may have used other lengths before explicit provisioning.
      (when (and provision? (not= 32 (fs/size path)))
        (throw (ex-info (str "Provisioning requires exactly 32 bytes in " path)
                        {:path (str path)})))))
  (bailey/init! {:keychain-path (config/bailey-keychain-path)
                 :read-server-password!! read-server-password!!}))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; keys

(defonce cert (atom nil))

;; TTL of 8 days, rotate every week (defined in schedules.clj)
(def online-key-lifetime-secs (* 8 24 3600))

(defn- log-cert-expiration! [old]
  ;; Decode here so a diagnostic failure cannot prevent renewal.
  (try
    (let [expiration (check-cert-expiration old)]
      (t/log! {:level :info :id ::cert-exp :data expiration}))
    (catch Exception ex
      (t/log! {:level :warn
               :id ::cert-exp-failed
               :msg "Could not read the previous online certificate's expiration"
               :data {:exception (.getName (class ex))}}))))

(defn- valid-at? [[start end] now]
  (and start end (<= start now) (< now end)))

(defn install-new-cert! []
  (when-let [old @cert]
    (log-cert-expiration! old))
  (let [new (mint-certificate online-key-lifetime-secs)]
    ;; Keep key I/O outside the lock. Recheck the active certificate here
    ;; so a swap cannot hide expiry or a clock rollback from supervision.
    (locking cert
      (let [current @cert
            now (util/now-micros)]
        (when (and current (not (valid-at? (:validity-micros current) now)))
          (throw (ex-info "Current online certificate is outside its signing window" {})))
        (when-not (valid-at? (:validity-micros new) now)
          (throw (ex-info "New online certificate is outside its signing window" {})))
        (reset! cert new)))
    (t/log! {:level :info
             :id ::cert-install
             :msg "Installed new online certificate"})))

(defn log-public-key []
  (let [data (read-longterm-public-key)]
    (t/log! {:level :info
             :id ::pub-key
             :data data})))

;;; ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; server

(defn- with-signing-certificate [generate]
  ;; Check the same immutable snapshot on both sides of protocol processing.
  ;; A renewal during a long batch cannot extend the old key's lifetime.
  (let [{:keys [validity-micros] :as current} @cert]
    (when (valid-at? validity-micros (util/now-micros))
      (let [result (generate current)]
        (when (valid-at? validity-micros (util/now-micros)) result)))))

(defn- message-limits []
  {:min-size-bytes (config/min-msg-size) :max-size-bytes (config/max-msg-size)})

;; Protocol 0.2.1 needs the extra selection pass. With the updated protocol
;; we only need it to distinguish a rejected input from a signing failure
;; when the responder reports an error.
(defn- eligible-request [^bytes packet expected opts batch?]
  (when-let [{:keys [version message message-len] :as parsed}
             (try (request/parse-request packet opts)
                  (catch clojure.lang.ExceptionInfo _ nil))]
    (let [requested (get message "SRV")]
      (when (and (>= (alength packet) config/min-packet-size)
                 (<= message-len (:max-size-bytes opts))
                 (not (and batch? (contains? #{0x80000001 0x80000002} version)))
                 (or (< version 0x8000000a) (nil? requested) (util/bytes= expected requested)))
        parsed))))

(defn- version-error! [event current version ex]
  ;; Let unexpected faults reach supervision, even when wrapped in ex-info.
  (let [{:keys [midpoint-micros validity-micros]} (ex-data ex)
        outside-window? (and (integer? midpoint-micros)
                             (= validity-micros (:validity-micros current))
                             (not (valid-at? validity-micros midpoint-micros)))]
    (when-not (and (instance? clojure.lang.ExceptionInfo ex)
                   (or (not (bytes? (get current version))) outside-window?))
      (throw ex)))
  (t/log! {:level :error
           :id event
           :msg "Failed to generate responses for one protocol version"
           :data {:version version :exception (.getName (class ex))}}))

(defn- single-result [packet current opts]
  (if (and (::keys/legacy-srv? current)
           (not (eligible-request packet (:srv current) opts false)))
    [[nil] 1]
    (try
      [[(s/respond (assoc opts :request-bytes packet :cert-map current))] nil]
      (catch clojure.lang.ExceptionInfo ex
        ;; A rejected packet and a failed response both have an empty slot.
        (if-let [req (eligible-request packet (:srv current) opts false)]
          (do (version-error! ::respond current (:version req) ex)
              [[nil] 0])
          [[nil] 1])))))

(defn- legacy-batch [packets current opts]
  ;; 0.2.1 catches Throwable inside batch-respond. Use its per-version
  ;; responder directly with the requests parsed during selection.
  (let [parse (fn [i packet]
                (when-let [req (eligible-request packet (:srv current) opts true)]
                  (assoc req :pos i)))
        groups (group-by :version (map-indexed parse packets))
        respond-group
        (fn [out version requests]
          (let [replies (try (s/batch-respond--single-version version requests current)
                             (catch clojure.lang.ExceptionInfo ex
                               (version-error! ::batch-version-failed current version ex)
                               []))]
            (reduce-kv (fn [out i reply] (assoc out (:pos (requests i)) reply))
                       out replies)))]
    ;; Rejected packets are the nil group and keep their original empty slots.
    [(reduce-kv respond-group (vec (repeat (count packets) nil)) (dissoc groups nil))
     (count (get groups nil))]))

(defn- batch-result
  "Return [replies rejection-count]. Omit the count when every missing
  reply is a rejection, the common case with the current protocol."
  [packets current opts]
  (if (::keys/legacy-srv? current)
    (legacy-batch packets current opts)
    (let [failed? (volatile! false)
          on-error (fn [v ex]
                     (version-error! ::batch-version-failed current v ex)
                     (vreset! failed? true))
          replies (s/batch-respond packets current (assoc opts :on-batch-error on-error))
          ;; A failed version can also contain rejected selectors. Recheck
          ;; only unanswered slots, and only after a group error.
          rejected (when @failed?
                     (reduce-kv (fn [n i reply]
                                  (if (or reply (eligible-request (nth packets i) (:srv current) opts true))
                                    n
                                    (inc n)))
                                0 replies))]
      [replies rejected])))

(defn- generate-replies
  "Return one slot per input. Count outcomes only after the certificate
  validity check has accepted the completed batch."
  [packets counters batch?]
  (let [[replies rejected]
        (with-signing-certificate
          (fn [current]
            (let [opts (message-limits)]
              (if batch?
                (batch-result packets current opts)
                (single-result (first packets) current opts)))))]
    (when counters
      (if replies
        (let [missing (reduce (fn [n reply] (if reply n (inc n))) 0 replies)
              rejected (or rejected missing)]
          (stats/add! counters :rejected rejected)
          (stats/add! counters :response-failed (- missing rejected)))
        (stats/add! counters :response-failed (count packets))))
    (or replies (vec (repeat (count packets) nil)))))

(defn respond-single ^bytes [packet]
  (first (generate-replies [packet] nil false)))

(defn respond-batch [packets]
  (generate-replies packets nil true))

(defn respond
  ([packets] (respond packets nil))
  ([packets counters]
   (generate-replies packets counters (not= 1 (count packets)))))

(defn- stop-pipeline! [server-map worker-map sender-done]
  (t/log! {:level :info :id ::shutdown :msg "Stopping UDP server..."})
  ;; Reject new puts and flush the final batch. The receiver and sender
  ;; share a socket, so closing it to wake the receiver must wait.
  (a/close! (:request-channel server-map))
  (let [timeout (a/timeout 200)
        [_ ch] (try
                 (a/alts!! [sender-done timeout] :priority true)
                 (finally ((:stop server-map))))]
    (when (= ch timeout)
      (t/log! {:level :warn :id ::shutdown-escalate
               :msg "UDP drain timed out. Discarding unsent replies."})
      ((:stop worker-map))))
  ((:join server-map) {:msec 200})
  (t/log! {:level :info :id ::shutdown-done :msg "Shutdown complete."})
  (t/stop-handlers!))

(defn launch-pipeline!
  "Attach the pipeline to a bound UDP server and return an idempotent stop function.
  The server's :termination promise receives the first failed stage or nil
  when shutdown was requested."
  [{:keys [channel request-channel termination] :as server-map}]
  (let [counters (or (:counters server-map) (stats/counters))
        batches (batcher/run-batcher! {:request-channel request-channel
                                       :max-batch (config/max-batch-size)
                                       :flush-ms (config/flush-ms)
                                       :termination termination})
        workers (worker/launch-workers! {:batch-channel batches
                                         :respond-fn #(respond % counters)
                                         :num-workers (config/num-workers)
                                         :termination termination})
        sender-done (sender/run-sender! {:response-channel (:response-channel workers)
                                         :datagram-channel channel
                                         :counters counters
                                         :termination termination})
        shutdown (delay
                   ;; Mark intentional shutdown before closing any channel.
                   ;; A failure already delivered by a stage still wins.
                   (when termination (deliver termination nil))
                   (stop-pipeline! server-map workers sender-done))]
    (fn [] (force shutdown))))

(defn launch
  "Start the server and return its stop function. Supply a promise to observe termination."
  ([] (launch (promise)))
  ([termination]
   (launch-pipeline! (server/run-server! (config/host) (config/port) termination))))

(defn add-shutdown-hook! [stop-fn]
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop-fn)))

(defn- fail-pipeline! [{:keys [stage cause]}]
  (try
    ;; Keep the stage visible in the journal even if logging itself failed.
    (binding [*out* *err*]
      (println (str "Fatal pipeline exit in " (name stage) " ("
                    (if cause (.getName (class cause)) "unexpected return") ")"))
      (flush))
    (t/log! {:level :fatal :id ::pipeline-failed
             :msg "Critical pipeline stage exited"
             :data {:stage stage}
             :error cause})
    (finally
      (System/exit 1))))

(defn- check-certificate! [termination]
  (locking cert
    (let [[start end] (:validity-micros @cert)
          now (util/now-micros)]
      (cond
        (>= now end)
        (supervision/exited! termination :certificate-expired
                             (ex-info "Online certificate expired" {:expires-us end :now-us now}))
        (< now start)
        (supervision/exited! termination :certificate-not-yet-valid
                             (ex-info "Clock precedes online certificate" {:starts-us start :now-us now}))
        :else (- end now)))))

(defn- await-termination [termination]
  ;; Check even on an idle server or while renewal is blocked. Re-read the
  ;; wall clock at least once a second to handle clock steps and new keys.
  (loop []
    (if-let [remaining-us (and (not (realized? termination))
                               (check-certificate! termination))]
      (let [wait-ms (min 1000 (quot (+ remaining-us 999) 1000))
            result (deref termination wait-ms ::tick)]
        (if (= ::tick result) (recur) result))
      @termination)))

(defn- run-service! []
  (install-new-cert!)
  (log-public-key)
  (let [termination (promise)
        stop-rotators! (sch/start-key-rotators!
                        {:termination termination
                         :rotate-bailey! rotate-bailey!
                         :install-new-cert! (fn [_] (install-new-cert!))})
        stop! (launch termination)]
    (add-shutdown-hook! (fn []
                          (deliver termination nil)
                          (try (stop-rotators!)
                               (finally (stop!)))))
    (when-let [failure (await-termination termination)]
      (fail-pipeline! failure))))

(defn run-cli
  "Return an exit status for one-shot commands. The service manages its own shutdown."
  [argv]
  (let [opts (try (config/load! argv)
                  (catch clojure.lang.ExceptionInfo ex {:error (ex-message ex)}))]
    (cond
      (:error opts) (do (binding [*out* *err*] (println (:error opts))) 1)
      (:help opts) (do (println (config/usage)) 0)
      :else
      (do
        (init-logging! (:log-path opts))
        (init-bailey!)
        (if (:provision-identity opts)
          (do (keys/make-secrets) 0)
          (run-service!))))))

(defn -main [& argv]
  (try
    (when-some [status (run-cli argv)]
      (t/stop-handlers!)
      (flush)
      (System/exit status))
    (catch Exception e
      (print-stack-trace e)
      (t/log! {:level :fatal
               :id ::fatal
               :error e
               :msg "Unhandled exception during startup"})
      (t/stop-handlers!)
      (flush)
      (Thread/sleep 10)
      (System/exit 1))))

(ns roughtime-server.sender
  (:require
   [clojure.core.async :as a]
   [roughtime-server.config :as config]
   [roughtime-server.stats :as stats]
   [roughtime-server.supervision :as supervision]
   [taoensso.telemere :as t])
  (:import
   (java.io IOException)
   (java.net InetSocketAddress)
   (java.nio ByteBuffer)
   (java.nio.channels ClosedChannelException DatagramChannel)))

(set! *warn-on-reflection* true)

(defn- send-failed! [ex]
  (t/log! {:level :warn
           :id ::send-failed
           :limit [[1 1000]]
           :msg "Dropped a UDP reply after a send failure"
           :data {:exception (.getName (class ex))}})
  :send-failed)

(defn- send-one!
  "Distinguish an invalid reply from a failed attempt to send it."
  [^DatagramChannel datagram-channel {:keys [src request-length response-bytes]} counters]
  (if (and (bytes? response-bytes)
           ;; RoughTime response MUST NOT exceed request length
           (<= (alength ^bytes response-bytes) request-length))
    (try
      (if (pos? (.send datagram-channel (ByteBuffer/wrap response-bytes) ^InetSocketAddress src))
        :sent
        :send-failed)
      ;; A closed socket affects every destination. Let the sender exit.
      (catch ClosedChannelException ex
        (stats/increment! counters :send-failed)
        (throw ex))
      (catch IOException ex (send-failed! ex))
      (catch IllegalArgumentException ex (send-failed! ex))
      (catch SecurityException ex (send-failed! ex)))
    :response-failed))

(defn- send-stats!
  [stats-ch request send-start-ns send-end-ns]
  (let [{:keys [received-ns queued-ns
                batched-ns batch-queued-ns
                worker-started-ns response-queued-ns
                batch-size]} request]
    ;; A stalled collector must never leave pending puts on the sender.
    (a/offer!
     stats-ch
     {:receive-and-queue (- queued-ns received-ns)
      :rcv-queue         (- batched-ns queued-ns)
      :batch-wait        (- batch-queued-ns batched-ns)
      :worker-queue      (- worker-started-ns batch-queued-ns)
      ;; Only worker processing is amortized across the batch.
      :respond           (quot (- response-queued-ns worker-started-ns) batch-size)
      :snd-queue         (- send-start-ns response-queued-ns)
      :send              (- send-end-ns send-start-ns)
      :total             (- send-end-ns received-ns)})))

(defn- send-batches!
  [{:keys [response-channel datagram-channel stats-channel counters]}]
  (loop []
    (when-let [batch (a/<!! response-channel)]
      (doseq [req batch]
        (let [start (System/nanoTime)
              outcome (send-one! datagram-channel req counters)
              end (System/nanoTime)]
          (stats/increment! counters outcome)
          (when (and (= :sent outcome) (not (send-stats! stats-channel req start end)))
            (stats/increment! counters :stats-dropped))))
      (recur))))

(defn- run-sender-loop! [{:keys [termination stats-channel] :as opts}]
  (try
    (supervision/run-stage! termination :sender #(send-batches! opts))
    (catch ClosedChannelException _ nil)
    (finally
      (a/close! stats-channel))))

(defn run-sender!
  "start a background thread which reads responses from `response-channel`
  and sends them via `datagram-channel`"
  [opts]
  (let [stats-ch (a/chan (config/stats-queue-depth))
        counters (or (:counters opts) (stats/counters))]
    (stats/stats-loop stats-ch counters)
    (a/thread (run-sender-loop! (assoc opts :stats-channel stats-ch :counters counters)))))

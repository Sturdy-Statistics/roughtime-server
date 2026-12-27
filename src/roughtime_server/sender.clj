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
  false)

(defn- send-one!
  "Return truthy only if the socket accepted the reply."
  [^DatagramChannel datagram-channel
   ^InetSocketAddress dest
   ^bytes request-bytes
   ^bytes response-bytes]
  (when (and
         (bytes? response-bytes)
         ;; RoughTime response MUST NOT exceed request length
         (<= (alength response-bytes)
             (alength request-bytes)))
    (try
      (pos? (.send datagram-channel (ByteBuffer/wrap response-bytes) dest))
      ;; A closed socket affects every destination. Let the sender exit.
      (catch ClosedChannelException ex (throw ex))
      (catch IOException ex (send-failed! ex))
      (catch IllegalArgumentException ex (send-failed! ex))
      (catch SecurityException ex (send-failed! ex)))))

(defn- send-stats!
  [stats-ch request send-start-ns dt-send]
  (let [{:keys [received-ns queued-ns
                batched-ns batch-queued-ns
                worker-started-ns response-queued-ns
                batch-size]} request]
    ;; A stalled collector must never leave pending puts on the sender.
    (a/offer!
     stats-ch
     { ;; throughput
      :receive-and-queue (- queued-ns received-ns)
      :batch             (quot (- batch-queued-ns batched-ns)           batch-size)
      :respond           (quot (- response-queued-ns worker-started-ns) batch-size)
      :send              dt-send
      ;; queueing: latency but not throughput
      :rcv-queue    (- batched-ns queued-ns)
      :worker-queue (- worker-started-ns batch-queued-ns)
      :snd-queue    (- send-start-ns response-queued-ns)})))

(defn- send-batches!
  [{:keys [response-channel datagram-channel stats-channel]}]
  (loop []
    (when-let [batch (a/<!! response-channel)]
      (let [send-start-ns (System/nanoTime)]
        (doseq [{:keys [src request-bytes response-bytes] :as req} batch]
          (let [t0 (System/nanoTime)]
            (when (send-one! datagram-channel src request-bytes response-bytes)
              (send-stats! stats-channel req send-start-ns (- (System/nanoTime) t0))))))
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
  (let [stats-ch (a/chan (config/stats-queue-depth))]
    ;; start the stats loop
    (stats/stats-loop stats-ch)
    (a/thread (run-sender-loop! (assoc opts :stats-channel stats-ch)))))

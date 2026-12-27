(ns roughtime-server.batcher
  (:require
   [clojure.core.async :as a]
   [roughtime-server.config :as config]))

(set! *warn-on-reflection* true)

(defn- pull-batch [first-req request-channel max-batch flush-ms]
  ;; Give an expired deadline priority even when requests are always ready.
  (let [ports (when (> max-batch 1)
                [(a/timeout flush-ms) request-channel])]
    (loop [batch [] req first-req]
      (let [batch (conj batch (assoc req :batched-ns (System/nanoTime)))]
        (if (>= (count batch) max-batch)
          batch
          ;; Both timeout and input closure yield nil and flush this batch.
          (if-let [next-req (first (a/alts!! ports :priority true))]
            (recur batch next-req)
            batch))))))

(defn- run-batcher-loop!
  [{:keys [request-channel batch-channel max-batch flush-ms]}]
  (try
    (loop []
      (when-let [first-req (a/<!! request-channel)]
        (let [batch (pull-batch first-req request-channel max-batch flush-ms)]
          (when (a/>!! batch-channel {:batch batch :batch-queued-ns (System/nanoTime)})
            (recur)))))
    (finally
      (a/close! batch-channel))))

(defn run-batcher!
  [{:keys [request-channel max-batch flush-ms]}]
  (let [batch-channel (a/chan (config/batch-queue-depth))]
    (a/thread
      (run-batcher-loop! {:request-channel request-channel
                          :batch-channel batch-channel
                          :max-batch max-batch
                          :flush-ms flush-ms}))
    batch-channel))

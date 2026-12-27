(ns roughtime-server.worker
  (:require
   [clojure.core.async :as a]
   [roughtime-server.config :as config]
   [roughtime-server.supervision :as supervision]))

(set! *warn-on-reflection* true)

(defn- process-batch
  "Build a batch of replies with destinations, request lengths and timing data."
  [batch' batch-respond]
  (let [t0            (System/nanoTime)
        {:keys [batch batch-queued-ns]} batch'
        batch-size    (count batch)
        request-batch (mapv :request-bytes batch)
        responses     (batch-respond request-batch)
        t1            (System/nanoTime)]
    (assert (= (count batch) (count responses)))
    (letfn [(reply [req rsp]
              (when rsp
                ;; The sender needs only the original length for its size check.
                {:src                (:src req)
                 :request-length     (alength ^bytes (:request-bytes req))
                 :response-bytes     rsp
                 :received-ns        (:received-ns req)
                 :queued-ns          (:queued-ns req)
                 :batched-ns         (:batched-ns req)
                 :batch-queued-ns    batch-queued-ns
                 :worker-started-ns  t0
                 :batch-size         batch-size
                 :response-queued-ns t1}))]
      (filterv some? (mapv reply batch responses)))))

(defn launch-workers!
  [{:keys [batch-channel respond-fn num-workers termination]}]
  (let [responses (a/chan (config/response-queue-depth))
        xf (map #(process-batch % respond-fn))
        ;; Transducer exceptions are handled inside core.async, separately
        ;; from completion of the pipeline's output loop.
        on-error (when termination #(supervision/exited! termination :workers %))
        done (a/pipeline-blocking num-workers responses xf batch-channel false on-error)]
    (a/take! done (fn [_]
                    (supervision/exited! termination :workers nil)
                    (a/close! responses)))
    {:response-channel responses
     :stop #(a/close! responses)}))

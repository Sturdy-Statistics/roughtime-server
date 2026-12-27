(ns roughtime-server.worker
  (:require
   [clojure.core.async :as a]
   [roughtime-server.config :as config]
   [roughtime-server.supervision :as supervision]))

(set! *warn-on-reflection* true)

(defn- process-batch
  "process a batch of requests.  returns a vector of maps
  {:src :response-bytes :received-ns :processed-ns}"
  [batch' batch-respond]
  ;; batch is {:src :request-bytes :received-ns :batched-ns}
  (let [t0            (System/nanoTime)
        {:keys [batch batch-queued-ns]} batch'
        batch-size    (count batch)
        request-batch (mapv :request-bytes batch)
        responses     (batch-respond request-batch)
        t1            (System/nanoTime)]
    (assert (= (count batch) (count responses)))
    (letfn [(xf [req rsp]
              ;; skip items without a response
              (when rsp (assoc req
                               :response-bytes rsp
                               :batch-queued-ns batch-queued-ns
                               :worker-started-ns t0
                               :batch-size batch-size
                               :response-queued-ns t1)))]
      ;; drop items without a response
      (filterv some? (mapv xf batch responses)))))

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

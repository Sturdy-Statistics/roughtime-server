(ns roughtime-server.batcher-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is testing]]
            [roughtime-server.batcher :as batcher]))

(defn- run-batches [ids max-batch make-timer]
  ;; Keep input ready and leave room for every request to flush separately.
  (let [capacity (max 1 (count ids))
        in (a/chan capacity)
        out (a/chan capacity)
        timeouts (atom [])]
    (doseq [id ids] (a/>!! in {:id id}))
    (a/close! in)
    (with-redefs [a/timeout (fn [^long ms]
                              (swap! timeouts conj ms)
                              (make-timer))]
      (#'batcher/run-batcher-loop! {:request-channel in
                                    :batch-channel out
                                    :max-batch max-batch
                                    :flush-ms 100}))
    (let [batches (into [] (take-while some?) (repeatedly #(a/poll! out)))]
      (is (= [nil out] (a/alts!! [out] :default ::still-open)))
      (doseq [{:keys [batch batch-queued-ns]} batches]
        (is (apply <= (conj (mapv :batched-ns batch) batch-queued-ns))))
      {:batches (mapv #(mapv :id (:batch %)) batches)
       :timeouts @timeouts})))

(deftest waiting-for-the-first-request
  (is (= {:batches [] :timeouts []}
         (run-batches [] 3 a/chan))))

(deftest one-timeout-per-batch
  (testing "a steady stream fills the first batch, then closure flushes the rest"
    (is (= {:batches [[1 2 3] [4 5]] :timeouts [100 100]}
           (run-batches [1 2 3 4 5] 3 a/chan))))
  (testing "a batch of size one is full immediately"
    (is (= {:batches [[1] [2]] :timeouts []}
           (run-batches [1 2] 1 a/chan)))))

(deftest expired-deadline-wins-over-ready-input
  (is (= {:batches [[1] [2] [3]] :timeouts [100 100 100]}
         (run-batches [1 2 3] 8 #(doto (a/chan) a/close!)))))

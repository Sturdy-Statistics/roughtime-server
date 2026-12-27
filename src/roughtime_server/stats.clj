(ns roughtime-server.stats
  (:require
   [clojure.core.async :as a]
   [taoensso.truss :refer [have]]
   [taoensso.telemere :as t])
  (:import (java.util.concurrent.atomic LongAdder)))

(set! *warn-on-reflection* true)

(defn counters
  "Cumulative counts for one server, independent of the timing queue."
  []
  (zipmap [:received :invalid-size :overload-dropped :rejected
           :response-failed :send-failed :sent :stats-dropped]
          (repeatedly #(LongAdder.))))

(defn increment! [counters k]
  (.increment ^LongAdder (get counters k)))

(defn add! [counters k n]
  (when (pos? n)
    (.add ^LongAdder (get counters k) n)))

(defn snapshot [counters]
  (update-vals counters (fn [^LongAdder counter] (.sum counter))))

(defn stats-loop [stats-ch]
  (a/go-loop [t-start  (System/currentTimeMillis)
              n-sample 0
              sums     {:receive-and-queue 0
                        :batch-wait 0
                        :total 0
                        :respond 0
                        :send 0
                        ;;
                        :rcv-queue 0
                        :worker-queue 0
                        :snd-queue 0}]
    (if-let [v (a/<! stats-ch)]
      (let [dt-ms (- (System/currentTimeMillis) t-start)]
        (if (or (>= n-sample 100000)
                (and (>= n-sample 1000) (>= dt-ms 3600000)))
          ;; flush stats
          (do
            (t/log!
             {:level :info
              :id :roughtime-server/stats
              :msg "performance stats"
              :data (update-vals sums #(quot % n-sample))})
            (recur (System/currentTimeMillis) 0 (update-vals sums (constantly 0))))

          ;; accumulate
          (recur t-start
                 (inc n-sample)
                 (merge-with + sums (update-vals v #(have integer? %))))))
      (t/log! {:level :info :id ::stats-closed :msg "Stats channel closed."}))))

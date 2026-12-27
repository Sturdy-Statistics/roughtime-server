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

(def ^:private sample-limit 100000)

(defn- deadline [] (a/timeout 60000))

(defn- report! [counters trigger n sums]
  (t/log! {:level :info
           :id :roughtime-server/stats
           :msg "UDP server statistics"
           :data {:trigger trigger
                  :counters (snapshot counters)
                  :samples n
                  :mean-ns (if (pos? n) (update-vals sums #(quot % n)) {})}}))

(defn stats-loop
  "Report cumulative server counts even when no successful sends produce
  samples. Timing averages cover only the samples since the last report."
  [stats-ch & [server-counters]]
  (let [counters (or server-counters (counters))
        first-tick (deadline)]
    (a/go-loop [tick first-tick n 0 sums {}]
      (let [[sample source] (a/alts! [tick stats-ch] :priority true)]
        (cond
          (= source tick)
          (do (report! counters :interval n sums)
              (recur (deadline) 0 {}))

          (nil? sample)
          (report! counters :shutdown n sums)

          :else
          (let [n (inc n)
                sums (merge-with + sums (update-vals sample #(have integer? %)))]
            (if (>= n sample-limit)
              ;; Retain a single timer even at high sample rates.
              (do (report! counters :sample-limit n sums)
                  (recur tick 0 {}))
              (recur tick n sums))))))))

(ns roughtime-server.stats-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is]]
            [roughtime-server.stats :as stats]
            [taoensso.telemere :as t]))

(defn- await-close [done]
  (is (= done (second (a/alts!! [done (a/timeout 2000)])))))

(defn- reports [{:keys [signals error]}]
  (is (nil? error))
  (mapv :data (filter #(= :roughtime-server/stats (:id %)) signals)))

(deftest every-sample-belongs-to-one-report
  (let [samples (a/chan 5)
        counters (stats/counters)
        timers (atom 0)]
    (doseq [n [1 3 9 15 35]] (a/>!! samples {:total n}))
    (a/close! samples)
    (with-redefs [stats/sample-limit 2
                  stats/deadline #(do (swap! timers inc) (a/chan))]
      (let [entries (reports (t/with-signals :trap
                               (await-close (stats/stats-loop samples counters))))]
        (is (= [2 2 1] (mapv :samples entries)))
        (is (= [:sample-limit :sample-limit :shutdown] (mapv :trigger entries)))
        (is (= [2 12 35] (mapv #(get-in % [:mean-ns :total]) entries)))
        (is (= 1 @timers) "Sample flushes must not start additional timers")))))

(deftest failures-reported-without-timing-samples
  (let [samples (a/chan 1)
        counters (stats/counters)
        tick (a/chan)
        first? (atom true)
        next-tick (promise)]
    (stats/increment! counters :send-failed)
    (with-redefs [stats/deadline #(if (compare-and-set! first? true false)
                                    tick
                                    (do (deliver next-tick true) (a/chan)))]
      (let [entries (reports
                     (t/with-signals :trap
                       (let [done (stats/stats-loop samples counters)]
                         (a/close! tick)
                         (is (deref next-tick 2000 false) "Timer fired before any success")
                         (stats/increment! counters :send-failed)
                         (a/>!! samples {:total 27})
                         (a/close! samples)
                         (await-close done))))]
        (is (= [0 1] (mapv :samples entries)))
        (is (= [:interval :shutdown] (mapv :trigger entries)))
        (is (= [{} {:total 27}] (mapv :mean-ns entries)))
        (is (= [1 2] (mapv #(get-in % [:counters :send-failed]) entries)))))))

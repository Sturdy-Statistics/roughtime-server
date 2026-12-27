(ns roughtime-server.receiver-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is]]
            [roughtime-server.config :as config]
            [roughtime-server.server-udp :as udp]
            [roughtime-server.stats :as stats])
  (:import (java.net InetSocketAddress)
           (java.nio ByteBuffer)
           (java.nio.channels DatagramChannel)
           (java.nio.channels.spi SelectorProvider)))

(defn- request-queue [depth counters]
  (with-redefs [config/request-queue-depth (constantly depth)]
    (#'udp/make-request-channel counters)))

(deftest count-only-evictions
  (let [counters (stats/counters)
        q (request-queue 3 counters)
        drops #(:overload-dropped (stats/snapshot counters))]
    (is (every? #(a/offer! q %) [1 2 3]))
    (is (zero? (drops)) "Filling the last free slot is not an eviction")
    (is (every? #(a/offer! q %) [4 5]))
    (is (= 2 (drops)) "Evictions are visible even while the batcher is stalled")
    (is (= 3 (a/poll! q)))
    (is (a/offer! q 6))
    (a/close! q)
    (is (false? (a/offer! q 7)))
    (is (= [4 5 6] (into [] (take-while some?) (repeatedly #(a/poll! q)))))
    (is (= 2 (drops)))))

(deftest take-cannot-slip-between-counting-and-insertion
  ;; Pause the producer inside the transducer with a full queue. A poll
  ;; must wait for the replacement and can only see the new value.
  (let [q (request-queue 1 (stats/counters))
        counting (promise)
        resume (promise)
        polling (promise)]
    (a/>!! q :old)
    (with-redefs [stats/increment! (fn [_ _] (deliver counting true) @resume)]
      (let [put (future (a/>!! q :new))]
        (try
          (is (deref counting 2000 false))
          (let [take (future (deliver polling true) (a/poll! q))]
            (is (deref polling 2000 false))
            (is (= ::blocked (deref take 100 ::blocked)))
            (deliver resume true)
            (is (= :new (deref take 2000 ::timeout)))
            (is (true? (deref put 2000 false))))
          (finally
            (deliver resume true)
            (a/close! q)))))))

(deftest simultaneous-puts-and-takes-account-for-every-request
  ;; An unlocked fullness check can race a take and overcount evictions.
  (let [counters (stats/counters)
        q (request-queue 8 counters)
        n 10000
        drained (a/thread (loop [n 0] (if (a/<!! q) (recur (inc n)) n)))]
    (dotimes [i n] (a/>!! q i))
    (a/close! q)
    (let [[taken channel] (a/alts!! [drained (a/timeout 5000)])]
      (is (= drained channel))
      (is (= n (+ (or taken 0) (:overload-dropped (stats/snapshot counters))))))))

(deftest receiver-counts-datagrams-before-size-rejection
  (let [counters (stats/counters)
        q (request-queue 1 counters)
        packets (atom [10 1024 4096 1024])
        socket (proxy [DatagramChannel] [(SelectorProvider/provider)]
                 (implCloseSelectableChannel [])
                 (receive [^ByteBuffer buf]
                   (if-let [n (first @packets)]
                     (do (swap! packets next)
                         (.put buf (byte-array n))
                         (InetSocketAddress. "127.0.0.1" 2002))
                     (.close this))))]
    (with-redefs [config/config (constantly (config/parse! []))]
      (#'udp/run-receiver! socket q nil counters))
    (is (= {:received 4 :invalid-size 2 :overload-dropped 1}
           (select-keys (stats/snapshot counters) [:received :invalid-size :overload-dropped])))
    (is (some? (a/poll! q)))
    (is (nil? (a/poll! q)))))

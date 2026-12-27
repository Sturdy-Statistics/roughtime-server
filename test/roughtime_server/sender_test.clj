(ns roughtime-server.sender-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is testing]]
            [roughtime-server.config :as config]
            [roughtime-server.sender :as sender]
            [roughtime-server.stats :as stats])
  (:import (java.net InetSocketAddress SocketException)
           (java.nio ByteBuffer)
           (java.nio.channels ClosedChannelException DatagramChannel UnresolvedAddressException)
           (java.nio.channels.spi SelectorProvider)))

(defn- reply [id]
  {:src (InetSocketAddress. "127.0.0.1" 2002)
   :request-length 1
   :response-bytes (byte-array [id])
   :received-ns 1 :queued-ns 2 :batched-ns 3 :batch-queued-ns 4
   :worker-started-ns 5 :response-queued-ns 6 :batch-size 1})

(defn- run-sender! [batches stats-ch send-fn]
  ;; Exercise the real size check and sender loop without opening a socket.
  (let [udp (proxy [DatagramChannel] [(SelectorProvider/provider)]
              (send [^ByteBuffer buf _] (send-fn (.get buf 0))))
        counters (stats/counters)
        responses (a/chan (count batches))]
    (doseq [batch batches] (a/>!! responses batch))
    (a/close! responses)
    (#'sender/run-sender-loop! {:response-channel responses
                                :datagram-channel udp
                                :counters counters
                                :stats-channel stats-ch})
    (select-keys (stats/snapshot counters)
                 [:sent :send-failed :response-failed :stats-dropped])))

(defn- check-stats [stats-ch expected-count]
  (is (= expected-count (count (take-while some? (repeatedly #(a/poll! stats-ch))))))
  (is (= [nil stats-ch] (a/alts!! [stats-ch] :default ::still-open))))

(deftest standalone-sender-without-server-counters
  (let [responses (a/chan 1)
        termination (promise)
        sent (atom 0)
        socket (proxy [DatagramChannel] [(SelectorProvider/provider)]
                 (send [_ _] (swap! sent inc) 1))]
    (a/>!! responses [(reply 1) (reply 2)])
    (a/close! responses)
    (with-redefs [config/stats-queue-depth (constantly 2)]
      (let [done (sender/run-sender! {:response-channel responses
                                      :datagram-channel socket
                                      :termination termination})]
        (is (= done (second (a/alts!! [done (a/timeout 2000)]))))
        (is (= 2 @sent))
        (is (= {:stage :sender :cause nil} (deref termination 0 ::timeout)))))))

(deftest per-request-latency-and-amortized-work
  (let [stats-ch (a/chan 1)
        req (assoc (reply 1) :batch-size 2 :batch-queued-ns 83
                   :worker-started-ns 90 :response-queued-ns 110)]
    ;; This request waited 80 ns for its partner. Only the worker's 20 ns
    ;; of processing is shared when computing the per-input cost.
    (#'sender/send-stats! stats-ch req 120 125)
    (is (= {:receive-and-queue 1 :rcv-queue 1 :batch-wait 80 :worker-queue 7
            :respond 10 :snd-queue 10 :send 5 :total 124}
           (a/poll! stats-ch)))))

(deftest sender-wait-includes-earlier-sends-in-the-batch
  (let [stats-ch (a/chan 2)
        batch (mapv #(assoc (reply %) :batch-size 2) [1 2])]
    (run-sender! [batch] stats-ch (constantly 1))
    (let [first-sample (a/poll! stats-ch)
          second-sample (a/poll! stats-ch)]
      (is (<= (+ (:snd-queue first-sample) (:send first-sample))
              (:snd-queue second-sample))))))

(deftest stalled-stats-collector
  (let [stats-ch (a/chan 1024)
        ;; Exceed both the stats buffer and core.async's pending put limit.
        batch (vec (repeat 256 (reply 1)))
        batches (conj (vec (repeat 9 batch)) [(reply 2)])
        sent (atom [])
        sender (future (run-sender! batches stats-ch (fn [id] (swap! sent conj id) 1)))]
    (try
      (is (= {:sent 2305 :send-failed 0 :response-failed 0 :stats-dropped 1281}
             (deref sender 5000 :timeout)))
      (is (= 2305 (count @sent)))
      (is (= 2 (peek @sent)))
      (check-stats stats-ch 1024)
      (finally
        (a/close! stats-ch)
        (future-cancel sender)))))

(deftest recoverable-send-failures
  (doseq [ex [(SocketException. "send failed")
              (UnresolvedAddressException.)
              (SecurityException. "destination denied")]]
    (testing (.getName (class ex))
      (let [stats-ch (a/chan 3)
            attempts (atom [])]
        (is (= {:sent 2 :send-failed 1 :response-failed 0 :stats-dropped 0}
               (run-sender! [[(reply 1) (reply 2)] [(reply 3)]] stats-ch
                            (fn [id]
                              (swap! attempts conj id)
                              (if (= id 1) (throw ex) 1)))))
        (is (= [1 2 3] @attempts))
        (check-stats stats-ch 2)))))

(deftest only-sample-sent-replies
  (let [stats-ch (a/chan 3)
        oversized (assoc (reply 1) :response-bytes (byte-array [1 1]))
        attempts (atom [])]
    (is (= {:sent 1 :send-failed 1 :response-failed 1 :stats-dropped 0}
           (run-sender! [[oversized (reply 2) (reply 3)]] stats-ch
                        (fn [id]
                          (swap! attempts conj id)
                          (if (= id 2) 0 1)))))
    (is (= [2 3] @attempts))
    (check-stats stats-ch 1)))

(deftest closed-socket-stops-the-sender
  (let [stats-ch (a/chan 2)
        attempts (atom [])]
    (run-sender! [[(reply 1) (reply 2)]] stats-ch
                 (fn [id]
                   (swap! attempts conj id)
                   (throw (ClosedChannelException.))))
    (is (= [1] @attempts))
    (check-stats stats-ch 0)))

(deftest unexpected-failures-remain-visible
  (let [stats-ch (a/chan 1)]
    (is (thrown? IllegalStateException
                 (run-sender! [[(reply 1)]] stats-ch
                              (fn [_] (throw (IllegalStateException.))))))
    (check-stats stats-ch 0)))

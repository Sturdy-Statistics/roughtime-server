(ns roughtime-server.sender-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is]]
            [roughtime-server.sender :as sender])
  (:import (java.net InetSocketAddress)
           (java.nio ByteBuffer)
           (java.nio.channels DatagramChannel)
           (java.nio.channels.spi SelectorProvider)))

(defn- reply [id]
  {:src (InetSocketAddress. "127.0.0.1" 2002)
   :request-bytes (byte-array 1)
   :response-bytes (byte-array [id])
   :received-ns 1 :queued-ns 2 :batched-ns 3 :batch-queued-ns 4
   :worker-started-ns 5 :response-queued-ns 6 :batch-size 1})

(defn- run-sender! [batches stats-ch send-fn]
  ;; Exercise the real size check and sender loop without opening a socket.
  (let [udp (proxy [DatagramChannel] [(SelectorProvider/provider)]
              (send [^ByteBuffer buf _] (send-fn (.get buf 0))))
        responses (a/chan (count batches))]
    (doseq [batch batches] (a/>!! responses batch))
    (a/close! responses)
    (#'sender/run-sender-loop! {:response-channel responses
                                :datagram-channel udp
                                :stats-channel stats-ch})))

(deftest stalled-stats-collector
  (let [stats-ch (a/chan 1024)
        ;; Exceed both the stats buffer and core.async's pending put limit.
        batch (vec (repeat 256 (reply 1)))
        batches (conj (vec (repeat 9 batch)) [(reply 2)])
        sent (atom [])
        sender (future
                 (run-sender! batches stats-ch (fn [id] (swap! sent conj id) 1))
                 :done)]
    (try
      (is (= :done (deref sender 5000 :timeout)))
      (is (= 2305 (count @sent)))
      (is (= 2 (peek @sent)))
      (is (= 1024 (count (take-while some? (repeatedly #(a/poll! stats-ch))))))
      (is (= [nil stats-ch] (a/alts!! [stats-ch] :default ::still-open)))
      (finally
        (a/close! stats-ch)
        (future-cancel sender)))))

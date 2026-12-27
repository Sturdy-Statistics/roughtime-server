(ns roughtime-server.size-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.request :as request]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.util :as u]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.server-udp :as udp]
            [taoensso.telemere :as t])
  (:import (java.nio ByteBuffer)))

(set! *warn-on-reflection* true)

(defn- parse-options [argv]
  ;; Capture the diagnostic instead of letting the CLI exit the test JVM.
  (with-redefs [config/print-errors! (fn [errors]
                                      (throw (ex-info (str/join "\n" errors) {})))]
    (config/parse! argv)))

(deftest size-options-at-startup
  (let [limits (juxt :min-msg-size :max-msg-size :max-batch-size)]
    (is (= [1012 2048 256] (limits (parse-options []))))
    (is (= [1012 4080 1024] (limits (parse-options ["--max-msg-size" "4080"
                                                   "--max-batch-size" "1024"]))))
    (is (= [1024 1024 1] (limits (parse-options ["--min-msg-size" "1024"
                                                 "--max-msg-size" "1024"
                                                 "--max-batch-size" "1"])))))
  (doseq [[args diagnostic]
          [[["--min-msg-size" "1008"] #"min-msg-size.*1012"]
           [["--min-msg-size" "1013"] #"min-msg-size.*4"]
           [["--max-msg-size" "2049"] #"max-msg-size.*4"]
           [["--min-msg-size" "2048" "--max-msg-size" "1024"] #"min-msg-size.*max-msg-size"]
           ;; A 4084-byte message plus the header fills the entire receive buffer.
           [["--max-msg-size" "4084"] #"max-msg-size.*4080"]
           [["--max-msg-size" "8192"] #"max-msg-size.*4080"]
           [["--max-batch-size" "1025"] #"max-batch-size.*1024"]
           [["--max-batch-size" "0"] #"max-batch-size"]]]
    (testing (str args)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo diagnostic (parse-options args))))))

(defn- receive [^bytes datagram min-size max-size]
  ;; DatagramChannel discards the remainder if the receive buffer fills.
  (let [buf (ByteBuffer/allocateDirect 4096)]
    (.put buf datagram 0 (min (.capacity buf) (alength datagram)))
    (#'udp/read-request-packet buf {:min-size min-size :max-size max-size})))

(deftest datagram-boundaries
  (doseq [[version minimum maximum accepted rejected]
          [[0 1012 2048 [1024 2048] [1012 1020 2052 2060]]
           [0x8000000c 1012 2048 [1012 1024 2048] [1008 2052]]
           [0 1024 1024 [1024] [1020 1028]]
           [0x8000000c 1024 1024 [1024] [1012 1020 1028]]
           [0x8000000c 1012 4080 [4080] [4084 4096 8192]]]]
    (testing (str "version " version ", message bounds " minimum "–" maximum)
      (let [packet #(request/make-request {:ver [version] :msg-size %})]
        (doseq [n accepted]
          (let [req (packet n)]
            (is (u/bytes= req (receive req minimum maximum)) (str "accept " n))))
        (doseq [n rejected]
          (is (nil? (receive (packet n) minimum maximum)) (str "drop " n))))))
  (testing "a full buffer is never treated as a complete request"
    (is (nil? (receive (byte-array 8192) 1012 4096)))))

(deftest configured-maximum-reaches-both-responders
  (let [lt (sign/gen-ed25519-kp)
        pub (:b64 (sign/format-public-key (.getPublic lt)))
        opts (parse-options ["--max-msg-size" "4080" "--max-batch-size" "1024"])
        google (request/make-request {:ver [0]})
        ietf (request/make-request {:msg-size 4080})
        short (request/make-request {:ver [0] :msg-size 1012})
        large (request/make-request {:msg-size 4084})]
    (with-redefs [config/config (constantly opts)
                  core/cert (atom (keys/mint-verified-certificate (.getPrivate lt) pub 3600))]
      (t/with-min-level :fatal
        (do
          (is (= [true] (mapv bytes? (core/respond [ietf]))))
          (is (= [true true] (mapv bytes? (core/respond [google ietf]))))
          (is (= [nil] (core/respond [short])))
          (is (= [nil] (core/respond [large])))
          (is (= [false true false] (mapv bytes? (core/respond [short google large]))))))
      (testing "even the largest allowed Google batch fits minimum-size requests"
        (let [replies (core/respond (vec (repeat (:max-batch-size opts) google)))]
          (is (= 1024 (count replies)))
          (is (every? #(and (bytes? %) (<= (alength ^bytes %) (alength google))) replies)))))))

(ns roughtime-server.worker-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.client :as client]
            [roughtime-protocol.compat :as compat]
            [roughtime-protocol.packet :as packet]
            [roughtime-protocol.request :as request]
            [roughtime-protocol.server :as protocol]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.srep :as srep]
            [roughtime-protocol.tlv :as tlv]
            [roughtime-protocol.util :as u]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.stats :as stats]
            [roughtime-server.worker :as worker]
            [taoensso.telemere :as t])
  (:import (java.net InetSocketAddress)))

(deftest response-queue-counts-batches
  (doseq [[args capacity] [[[] 64] [["--response-queue-depth" "3"] 3]]]
    (let [opts (config/parse! args)
          input (a/chan)
          batch (vec (repeat (:max-batch-size opts) {:response-bytes (byte-array 1)}))]
      (with-redefs [config/config (constantly opts)]
        (let [{:keys [response-channel]} (worker/launch-workers!
                                          {:batch-channel input :num-workers 1
                                           :respond-fn identity})]
          (try
            ;; No sender. Exactly this many complete batches should fit.
            (is (every? true? (repeatedly capacity #(a/offer! response-channel batch))))
            (is (not (a/offer! response-channel batch)))
            (finally
              (a/close! input))))))))

(defn- datagram [i draft]
  (let [version (+ 0x80000000 draft)
        nonce (byte-array (compat/required-nonce-length version) (byte i))]
    {:src (InetSocketAddress. "127.0.0.1" (+ 12000 i))
     :request-bytes (request/make-request {:ver [version] :nonce nonce})}))

(deftest replies-keep-request-length-without-payload
  (let [batch (mapv (fn [n] {:src n :request-bytes (byte-array n)
                             :received-ns 1 :queued-ns 2 :batched-ns 3})
                    [1024 1036 2048])
        replies (#'worker/process-batch {:batch batch :batch-queued-ns 4}
                                        (fn [_] [(byte-array 32) nil (byte-array 64)]))
        timing (juxt :received-ns :queued-ns :batched-ns :batch-queued-ns :batch-size)]
    (is (= [1024 2048] (mapv :request-length replies)))
    (is (not-any? #(contains? % :request-bytes) replies))
    (is (= [1024 2048] (mapv :src replies)))
    (is (= [32 64] (mapv #(alength ^bytes (:response-bytes %)) replies)))
    (is (every? #(= [1 2 3 4 3] (timing %)) replies))))

(deftest single-request-only-drafts
  (let [lt (sign/gen-ed25519-kp)
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic lt)))]
    (with-redefs [core/cert (atom (protocol/mint-new-certificate-map (.getPrivate lt)))
                  config/config (constantly (config/parse! []))]
      (doseq [[drafts kept] [[[1] [0]]
                             [[2] [0]]
                             [[1 2 1 2] []]
                             [[1 8 2 8] [1 3]]]]
        (testing (str "UDP batch with drafts " drafts)
          (let [batch (mapv datagram (range) drafts)
                expected (mapv batch kept)
                replies (#'worker/process-batch {:batch batch} core/respond)]
            (is (= (mapv :src expected) (mapv :src replies)))
            ;; Match each reply to the original datagram for that destination.
            (doseq [[req reply] (map vector expected replies)]
              (let [exchange (client/response->exchange
                              {:request-bytes (:request-bytes req)
                               :response-bytes {:bytes (:response-bytes reply)}
                               :server-map {:public-key pub}})]
                (is (= :ok (client/validate-response exchange)))))))))))

(deftest srv-selection-preserves-destinations
  (let [lt (sign/gen-ed25519-kp)
        public (sign/public-key->raw-pub32 (.getPublic lt))
        pub (u/bytes->b64 public)
        other (sign/public-key->raw-pub32 (.getPublic (sign/gen-ed25519-kp)))
        mint #(keys/mint-verified-certificate (.getPrivate lt) pub 3600)
        matching (request/make-request {:public-key public})
        unknown (request/make-request {:public-key other})
        absent (request/make-request {})
        malformed (-> (request/make-request-msg {})
                      tlv/decode-rt-message
                      (assoc "SRV" (byte-array 28))
                      tlv/encode-rt-message
                      packet/encode-packet)]
    (with-redefs [core/cert (atom (mint))
                  config/config (constantly (config/parse! []))]
      (doseq [[requests kept] [[[matching] [0]]
                               [[unknown] []]
                               [[malformed] []]
                               [[absent] [0]]
                               [[unknown malformed] []]
                               [[unknown matching malformed absent] [1 3]]]]
        (let [batch (mapv (fn [i req] {:src i :request-bytes req}) (range) requests)
              {:keys [signals error]}
              (t/with-signals :trap
                (let [replies (#'worker/process-batch {:batch batch} core/respond)]
                  (is (= kept (mapv :src replies)))
                  (doseq [{:keys [src response-bytes]} replies]
                    (is (= :ok (client/validate-response
                                (client/response->exchange
                                 {:request-bytes (requests src)
                                  :response-bytes {:bytes response-bytes}
                                  :server-map {:public-key pub}})))))))]
          (is (nil? error))
          (is (empty? signals) "An unmatched selector is a silent drop")))
      (reset! core/cert (mint))
      (is (= [false true] (mapv bytes? (core/respond [unknown matching])))))))

(deftest rejected-requests-and-response-failures
  (let [lt (sign/gen-ed25519-kp)
        public (sign/public-key->raw-pub32 (.getPublic lt))
        cert (keys/mint-verified-certificate (.getPrivate lt) (u/bytes->b64 public) 3600)
        google (request/make-request {:ver [0]})
        early (request/make-request {:ver [0x80000002]})
        valid (request/make-request {:ver [0x8000000c] :public-key public})
        foreign (request/make-request {:ver [0x8000000c] :public-key (byte-array 32)})
        junk (byte-array 1024)
        check (fn [packets expected rejected failed]
                (let [counters (stats/counters)
                      parse request/parse-request
                      calls (atom 0)
                      replies (with-redefs [request/parse-request
                                            (fn [packet opts]
                                              (swap! calls inc)
                                              (parse packet opts))]
                                (core/respond packets counters))]
                  (is (<= @calls (count packets)) "Classifying outcomes must not reparse requests")
                  (is (= expected (mapv bytes? replies)))
                  (is (= [rejected failed]
                         ((juxt :rejected :response-failed) (stats/snapshot counters))))))]
    (with-redefs [core/cert (atom cert)
                  config/config (constantly (config/parse! []))]
      (t/with-min-level :fatal
        (do
          (check [early] [true] 0 0)
          (check [junk] [false] 1 0)
          (check [foreign] [false] 1 0)
          (check [early junk foreign google] [false false false true] 3 0)
          ;; The clock can leave the window while sampling one version's MIDP.
          (let [build srep/srep-bytes
                window (:validity-micros cert)]
            (with-redefs [srep/srep-bytes
                          (fn [root opts]
                            (build root (if (= 0x8000000c (:version opts))
                                          (assoc opts :midp (quot (second window) 1000000))
                                          opts)))]
              (check [valid] [false] 0 1)
              (check [valid foreign early junk google valid]
                     [false false false false true false] 3 2)))
          ;; One signing error affects two requests. The foreign selector
          ;; in that same group would never have been signed.
          (swap! core/cert dissoc 0x8000000c)
          (check [valid] [false] 0 1)
          (check [valid foreign early junk google valid]
                 [false false false false true false] 3 2)
          (reset! core/cert (assoc cert :validity-micros [0 1]))
          (check [google] [false] 0 1)
          (check [google google] [false false] 0 2))))))

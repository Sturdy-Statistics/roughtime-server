(ns roughtime-server.pipeline-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [roughtime-protocol.server :as protocol]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.schedules :as schedules]
            [roughtime-server.server-udp :as udp]
            [roughtime-server.worker :as worker]
            [taoensso.telemere :as t])
  (:import (java.net InetSocketAddress PortUnreachableException)
           (java.nio.channels ClosedChannelException DatagramChannel)
           (java.nio.channels.spi SelectorProvider)
           (java.util.concurrent TimeUnit)))

;; Keep expected errors from the injected faults out of the test runner log.
(use-fixtures :each (fn [test!] (t/with-min-level :fatal (test!))))

(defn- receiver
  ([] (receiver (a/chan 1)))
  ([requests]
   {:request-channel requests
    :termination (promise)
    :stop #(a/close! requests)
    :join (fn [_])}))

(defn- with-pipeline [server check!]
  (with-redefs [config/config (constantly {:num-workers 1 :max-batch-size 1 :flush-ms 10
                                          :batch-queue-depth 2 :response-queue-depth 2
                                          :stats-queue-depth 2})
                t/stop-handlers! (fn [])]
    (let [stop! (core/launch-pipeline! server)]
      (try
        (check! stop!)
        (finally (stop!))))))

(deftest intentional-stop
  (let [{:keys [termination stop] :as server} (receiver)
        stops (atom 0)]
    (with-pipeline (assoc server :stop #(do (swap! stops inc) (stop)))
      (fn [stop!] (stop!)))
    (is (= 1 @stops))
    (is (nil? (deref termination 100 ::timeout)))))

(deftest stalled-sender-sheds-old-requests-and-recovers
  ;; Use single-request batches and a small input queue. Keep the production
  ;; response depth and leave room for core.async's in-flight work.
  (let [opts (assoc (config/parse! []) :num-workers 1 :max-batch-size 1
                    :batch-queue-depth 1 :request-queue-depth 128)
        stalled (promise)
        resume (promise)
        processed (atom 0)
        backlog (promise)
        sent (atom [])
        drained (promise)
        recovered (promise)
        socket (proxy [DatagramChannel] [(SelectorProvider/provider)]
                 (send [_ ^InetSocketAddress dest]
                   (let [id (.getPort dest)]
                     (when (= id 1)
                       (deliver stalled true)
                       @resume)
                     (swap! sent conj id)
                     (case id
                       256 (deliver drained true)
                       257 (deliver recovered true)
                       nil)
                     1)))
        ;; One send is blocked and 64 batches fit in the response queue.
        respond (fn [_]
                  (when (= 66 (swap! processed inc)) (deliver backlog true))
                  [(byte-array 1)])]
    (with-redefs [config/config (constantly opts)
                  core/respond respond
                  t/stop-handlers! (fn [])]
      (let [requests (#'udp/make-request-channel)
            server (assoc (receiver requests) :channel socket)
            stop! (core/launch-pipeline! server)
            submit! (fn [id]
                      (let [now (System/nanoTime)]
                        (a/offer! requests {:src (InetSocketAddress. "127.0.0.1" (int id))
                                            :request-bytes (byte-array 1)
                                            :received-ns now :queued-ns now})))]
        (try
          (is (every? submit! (range 1 129)))
          (is (deref stalled 3000 false))
          (is (deref backlog 3000 false))
          ;; One full input queue of fresh traffic replaces the older backlog.
          (is (every? submit! (range 129 257)))
          (deliver resume true)
          (is (deref drained 3000 false))
          (is (= (range 1 66) (take 65 @sent)))
          (is (not-any? #{128} @sent))
          (is (= (range 129 257) (take-last 128 @sent)))
          (is (submit! 257))
          (is (deref recovered 3000 false))
          (is (not (realized? (:termination server))))
          (finally
            (deliver resume true)
            (stop!)))))))

(deftest receiver-failure
  (let [{:keys [termination request-channel]} (receiver)
        calls (atom 0)
        cause (IllegalStateException. "receiver failed")
        socket (proxy [DatagramChannel] [(SelectorProvider/provider)]
                 (implCloseSelectableChannel [])
                 (receive [_]
                   (if (= 1 (swap! calls inc))
                     (throw (PortUnreachableException.))
                     (do (.close this) (throw cause)))))]
    (with-redefs [config/config (constantly {:min-msg-size 1 :max-msg-size 2048})]
      (#'udp/run-receiver! socket request-channel termination))
    (is (= 2 @calls))
    (is (= {:stage :receiver :cause cause} (deref termination 0 ::timeout)))
    (is (not (.isOpen socket)))
    (is (= [nil request-channel] (a/alts!! [request-channel] :default ::still-open)))))

(deftest unexpected-batcher-exit
  (let [{:keys [termination request-channel] :as server} (receiver)]
    (with-pipeline server
      (fn [_]
        (a/close! request-channel)
        (is (= :batcher (:stage (deref termination 2000 ::timeout))))))
    (is (= :batcher (:stage (deref termination 0 ::timeout))))))

(deftest unexpected-worker-exception
  (doseq [cause [(IllegalStateException. "worker failed")
                 (AssertionError. "worker invariant failed")]]
    (let [{:keys [termination request-channel] :as server} (receiver)]
      (with-redefs [core/respond (fn [_] (throw cause))]
        (with-pipeline server
          (fn [_]
            (a/>!! request-channel {:request-bytes (byte-array 1)})
            (is (= {:stage :workers :cause cause} (deref termination 2000 ::timeout)))))))))

(deftest recoverable-protocol-errors
  (testing "a rejected request keeps its slot and cannot trip the worker count check"
    (let [reject (fn [& _] (throw (ex-info "invalid request" {})))
          packet (byte-array 1)]
      (with-redefs [config/min-msg-size (constantly 1)
                    protocol/respond reject
                    protocol/batch-respond reject]
        (is (= [nil] (core/respond [packet])))
        (is (= [nil nil] (core/respond [packet packet])))))))

(deftest unexpected-worker-completion
  (let [termination (promise)
        batches (a/chan)]
    (with-redefs [config/response-queue-depth (constantly 2)]
      (worker/launch-workers! {:batch-channel batches :num-workers 1
                               :respond-fn identity :termination termination}))
    (a/close! batches)
    (is (= :workers (:stage (deref termination 2000 ::timeout))))))

(deftest unexpected-sender-exit
  (let [{:keys [termination request-channel] :as server} (receiver)
        cause (ClosedChannelException.)
        socket (proxy [DatagramChannel] [(SelectorProvider/provider)]
                 (send [_ _] (throw cause)))]
    (with-redefs [core/respond identity]
      (with-pipeline (assoc server :channel socket)
        (fn [_]
          (a/>!! request-channel {:request-bytes (byte-array 1)})
          (is (= {:stage :sender :cause cause} (deref termination 2000 ::timeout))))))))

;; Run the service entry point in a child JVM so the real exit status is tested
;; without opening a socket, reading credentials or starting scheduled jobs.
(defn -main []
  (let [server (receiver)]
    (a/close! (:request-channel server))
    (with-redefs [core/init-logging! (fn [_])
                  core/init-bailey! (fn [])
                  core/install-new-cert! (fn [])
                  core/log-public-key (fn [])
                  schedules/start-key-rotators! (fn [_] (fn []))
                  udp/run-server! (fn [_ _ termination] (assoc server :termination termination))]
      (core/-main))))

(deftest service-fails-visibly
  (let [cmd [(str (System/getProperty "java.home") "/bin/java")
             "-cp" (System/getProperty "java.class.path")
             "clojure.main" "-m" "roughtime-server.pipeline-test"]
        child (.start (doto (ProcessBuilder. ^java.util.List cmd)
                        (.redirectErrorStream true)))]
    (try
      (if (.waitFor child 30 TimeUnit/SECONDS)
        (let [output (slurp (.getInputStream child))]
          (is (= 1 (.exitValue child)) output)
          (is (re-find #"Fatal pipeline exit in batcher" output) output))
        (is false "Service stayed alive after the batcher stopped"))
      (finally
        (when (.isAlive child) (.destroyForcibly child))))))

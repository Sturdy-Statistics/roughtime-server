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
  (:import (java.net PortUnreachableException)
           (java.nio.channels ClosedChannelException DatagramChannel)
           (java.nio.channels.spi SelectorProvider)
           (java.util.concurrent TimeUnit)))

;; Keep expected errors from the injected faults out of the test runner log.
(use-fixtures :each (fn [test!] (t/with-min-level :fatal (test!))))

(defn- receiver []
  (let [requests (a/chan 1)]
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
                  schedules/start-key-rotators! (fn [_])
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

(ns roughtime-server.pipeline-test
  (:require [clojure.core.async :as a]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [roughtime-protocol.request :as rq]
            [roughtime-protocol.sig :as sig]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.util :as u]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.schedules :as schedules]
            [roughtime-server.server-udp :as udp]
            [roughtime-server.stats :as stats]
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

(defn- recording-receiver [events]
  (let [{:keys [stop] :as server} (receiver (a/chan 3))
        socket (proxy [DatagramChannel] [(SelectorProvider/provider)]
                 (implCloseSelectableChannel [] (swap! events conj :closed))
                 (send [_ ^InetSocketAddress dest]
                   (when-not (.isOpen this) (throw (ClosedChannelException.)))
                   (swap! events conj (.getPort dest))
                   1))]
    (assoc server :channel socket :thread (Thread.)
           :stop #(do (.close socket) (stop)))))

(defn- request [port]
  (let [now (System/nanoTime)]
    {:src (InetSocketAddress. "127.0.0.1" (int port))
     :request-bytes (byte-array 1)
     :received-ns now :queued-ns now}))

(deftest shutdown-sends-queued-replies-before-closing-the-socket
  (let [events (atom [])
        {:keys [request-channel termination] :as server} (recording-receiver events)]
    ;; Two requests fill a batch. Only closing intake can flush the third in time.
    (doseq [port [1 2 3]] (a/>!! request-channel (request port)))
    (with-redefs [core/respond (fn [batch _] batch)
                  config/max-batch-size (constantly 2)
                  config/flush-ms (constantly 60000)]
      (with-pipeline server (fn [stop!] (stop!))))
    (is (= [1 2 3 :closed] @events))
    (is (nil? (deref termination 0 ::timeout)))))

(deftest shutdown-bounds-the-wait-for-a-stalled-worker
  (let [events (atom [])
        {:keys [request-channel termination] :as server} (recording-receiver events)
        started (promise)
        resume (promise)
        draining (promise)
        deadline (a/chan)]
    (with-redefs [core/respond (fn [batch _] (deliver started true) @resume batch)]
      (with-pipeline server
        (fn [stop!]
          (try
            (a/>!! request-channel (request 1))
            (is (deref started 2000 false))
            ;; Control the deadline so the assertions never race the clock.
            (with-redefs [a/timeout (fn [^long ms] (deliver draining ms) deadline)]
              (let [stopped (future (stop!) :stopped)]
                (is (= 200 (deref draining 2000 ::timeout)))
                (is (false? (a/offer! request-channel (request 2))))
                (is (empty? @events))
                (a/close! deadline)
                (is (= :stopped (deref stopped 2000 ::timeout)))
                (is (= [:closed] @events))
                (is (nil? (deref termination 0 ::timeout)))))
            (finally
              (a/close! deadline)
              (deliver resume true))))))))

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
        respond (fn [_ _]
                  (when (= 66 (swap! processed inc)) (deliver backlog true))
                  [(byte-array 1)])]
    (with-redefs [config/config (constantly opts)
                  core/respond respond
                  t/stop-handlers! (fn [])]
      (let [counters (stats/counters)
            requests (#'udp/make-request-channel counters)
            server (assoc (receiver requests) :channel socket :counters counters)
            stop! (core/launch-pipeline! server)
            submit! #(a/offer! requests (request %))]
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
          (stop!)
          (let [{:keys [sent overload-dropped]} (stats/snapshot counters)]
            (is (= 257 (+ sent overload-dropped)))
            (is (pos? overload-dropped)))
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
      (#'udp/run-receiver! socket request-channel termination (stats/counters)))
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
      (with-redefs [core/respond (fn [_ _] (throw cause))]
        (with-pipeline server
          (fn [_]
            (a/>!! request-channel {:request-bytes (byte-array 1)})
            (is (= {:stage :workers :cause cause} (deref termination 2000 ::timeout)))))))))

(deftest unexpected-signing-errors-reach-supervision
  ;; Exercise the actual response code, including the per-version batch handler.
  (let [lt (sign/gen-ed25519-kp)
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic lt)))
        cert (keys/mint-verified-certificate (.getPrivate lt) pub 3600)
        packet (rq/make-request {:ver [0]})]
    (doseq [size [1 2]
            cause [(IllegalStateException. "unexpected signer failure")
                   (ex-info "unexpected signer failure" {})]]
      (testing (str "batch size " size " with " (class cause))
        (let [input (a/chan 1)
              termination (promise)
              counters (stats/counters)]
          (with-redefs [core/cert (atom cert)
                        config/config (constantly (config/parse! []))
                        sig/sign-srep (fn [& _] (throw cause))]
            (worker/launch-workers! {:batch-channel input :num-workers 1
                                     :respond-fn #(core/respond % counters)
                                     :termination termination})
            (try
              (a/>!! input {:batch (vec (repeat size {:request-bytes packet}))})
              (is (= {:stage :workers :cause cause} (deref termination 2000 ::timeout)))
              (is (zero? (:response-failed (stats/snapshot counters))))
              (finally (a/close! input)))))))))

(deftest recoverable-protocol-errors
  (testing "a rejected request keeps its slot and cannot trip the worker count check"
    (let [packet (byte-array 1)]
      (with-redefs [core/cert (atom {:validity-micros [0 Long/MAX_VALUE]})
                    config/config (constantly (config/parse! []))]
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
    (with-redefs [core/respond (fn [batch _] batch)]
      (with-pipeline (assoc server :channel socket)
        (fn [_]
          (a/>!! request-channel {:request-bytes (byte-array 1)})
          (is (= {:stage :sender :cause cause} (deref termination 2000 ::timeout))))))))

;; Run the service entry point in a child JVM so the real exit status is tested
;; without opening a socket, reading credentials or starting scheduled jobs.
(defn -main [stage]
  (let [server (receiver)
        start 1700000000000000
        end (+ start (* core/online-key-lifetime-secs 1000000))
        now (atom start)]
    (when (= stage "batcher") (a/close! (:request-channel server)))
    (with-redefs [core/init-logging! (fn [_])
                  core/init-bailey! (fn [])
                  core/install-new-cert! #(reset! core/cert {:validity-micros [start end]})
                  core/log-public-key (fn [])
                  u/now-micros (fn ^long [] (first (swap-vals! now inc)))
                  schedules/start-key-rotators! (fn [_] (fn []))
                  udp/run-server! (fn [_ _ termination]
                                    ;; No traffic. The first clock check is 1 µs before
                                    ;; expiry and the next one is at the deadline.
                                    (when (= stage "certificate-expired")
                                      (reset! now (dec end)))
                                    (assoc server :termination termination))]
      (core/-main))))

(defn- check-fatal-exit [stage]
  (let [cmd [(str (System/getProperty "java.home") "/bin/java")
             "-cp" (System/getProperty "java.class.path")
             "clojure.main" "-m" "roughtime-server.pipeline-test" stage]
        child (.start (doto (ProcessBuilder. ^java.util.List cmd)
                        (.redirectErrorStream true)))
        output (future (slurp (.getInputStream child)))]
    (try
      (if (.waitFor child 120 TimeUnit/SECONDS)
        (let [out @output]
          (is (= 1 (.exitValue child)) out)
          (is (.contains ^String out (str "Fatal pipeline exit in " stage)) out))
        (is false (str "Service stayed alive after " stage)))
      (finally
        (when (.isAlive child) (.destroyForcibly child))))))

(deftest service-fails-visibly
  (check-fatal-exit "batcher"))

(deftest idle-server-exits-at-expiry
  (check-fatal-exit "certificate-expired"))

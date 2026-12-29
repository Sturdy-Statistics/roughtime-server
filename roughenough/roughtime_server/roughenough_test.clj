(ns roughtime-server.roughenough-test
  "Run the real Roughenough P-384 client against the local UDP pipeline."
  (:require [clojure.java.shell :refer [sh]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.p384 :as p384]
            [roughtime-protocol.server :as protocol]
            [roughtime-protocol.util :as u]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.server-udp :as udp])
  (:import (java.security KeyPair)
           (java.nio.channels DatagramChannel)))

(set! *warn-on-reflection* true)

(defn- query [port ^KeyPair pair]
  (let [binary (or (System/getenv "ROUGHENOUGH_CLIENT")
                   (throw (ex-info "Set ROUGHENOUGH_CLIENT to the Rust client binary" {})))
        pin (u/bytes->b64 (p384/encode-public-key (.getPublic pair)))
        {:keys [exit out err]} (sh binary "127.0.0.1" (str port) "--pub-key" pin
                                   "--timeout" "2" "--zulu" :env {})]
    [exit (str out err)]))

(defn- check-time [port lt]
  (let [[status output] (query port lt)]
    (is (zero? status) output)
    (is (str/includes? output "(+/-10s)") output)))

(deftest signed-p384-udp
  (let [lt (p384/gen-key-pair)
        certs (protocol/mint-p384-certificate-map lt)]
    (with-redefs [core/cert (atom certs)
                  config/config (constantly (config/parse! []))]
      (let [receiver (udp/run-server! "127.0.0.1" 0)]
        (with-open [^DatagramChannel channel (:channel receiver)]
          (let [port (.getPort ^java.net.InetSocketAddress (.getLocalAddress channel))
                stop! (core/launch-pipeline! receiver)]
            (try
              (testing "the reference client authenticates the time and radius"
                (check-time port lt))
              (testing "a different long-term key selects no server"
                (let [[status output] (query port (p384/gen-key-pair))]
                  (is (not (zero? status)) output)
                  (is (str/includes? output "timeout waiting for server response") output)))
              (testing "a dropped request leaves the pipeline responsive"
                (check-time port lt))
              (finally (stop!)))))))))

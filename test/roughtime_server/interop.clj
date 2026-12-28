(ns roughtime-server.interop
  "Opt-in UDP integration check against Tanner Ryan's independent Go client."
  (:require [clojure.java.shell :refer [sh]]
            [clojure.string :as str]
            [roughtime-protocol.sign :as sign]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.server-udp :as udp])
  (:import (java.time Duration Instant)
           (java.time.format DateTimeParseException)))

;; Keep the release checks independent of the protocol library under test.
;; Otherwise an old JAR can pass by omitting v1 from its supported versions.
(def ^:private release-probes
  ["Google" "v1" "draft-01" "draft-02" "draft-03" "draft-04" "draft-06"
   "draft-08" "draft-09" "draft-10" "draft-11" "draft-12"])

(defn selected-versions [selection]
  (let [versions (if selection (str/split (str/trim selection) #"\s+") release-probes)]
    (when-not (and (seq versions) (every? (set release-probes) versions))
      (throw (ex-info (str "Choose RT_VERSIONS from " (str/join " " release-probes)) {})))
    versions))

(defn- check-time [midpoint local]
  (try
    (let [delta (.abs (Duration/between (Instant/parse midpoint) (Instant/parse local)))]
      (when (pos? (compare delta (Duration/ofSeconds 10)))
        (str "Local time " local " outside signed interval around " midpoint)))
    (catch DateTimeParseException _ "Invalid timestamp in verified result")))

(defn check-result
  "Return a failure reason or nil. Check the pinned CLI's verified fields only."
  [version {:keys [exit out err]}]
  (let [probe-error (second (re-find #"(?m)^Probe error: (.+)$" out))
        verified    (second (re-find #"(?s)=== Verified Result ===\n(.*?)\n===" out))
        field       (fn [pattern] (second (re-find pattern (or verified ""))))
        midpoint    (field #"(?m)^Midpoint: +(.+)$")
        local       (field #"(?m)^Local time: +(.+)$")
        radius      (field #"(?m)^Radius: +(.+)$")]
    (cond
      ;; A successful untyped draft-12/13 fallback must not mask a failed TYPE probe.
      probe-error probe-error
      (not (zero? exit)) (str "Go client exited " exit " " (str/trim err))
      (and (= version "v1") (not (re-find #"(?m)^=== Forced Version: RFC 10049 v1 ===$" out)))
      "Missing forced RFC v1 probe"
      (and (= version "draft-12") (not (str/includes? out "14+ (TYPE)")))
      "Missing typed draft-12 response"
      (not (re-find #"(?m)^Amplification: +ok " out)) "Missing or failed UDP size check"
      (not (and midpoint local radius)) "Incomplete verified result"
      (not= "10s" radius) (str "Expected 10s radius, received " radius)
      :else (check-time midpoint local))))

(defn- probe! [cli address public-key version]
  ;; The pinned CLI checks signed SREP.VER against -ver but only prints VERS.
  ;; Strict v1 also rejects the draft signature contexts accepted by -flex.
  (let [args [cli "-addr" address "-pubkey" public-key "-ver" version
              "-retries" "1" "-timeout" "1s" "-scan-timeout" "6s"]
        result (apply sh (cond-> args (not= version "v1") (conj "-flex")))
        reason (check-result version result)]
    (if reason
      (println "FAIL" version reason)
      (println "PASS" version))
    (when (= "1" (System/getenv "RT_VERBOSE"))
      (print (:out result) (:err result)))
    (flush)
    (nil? reason)))

(defn- check-server! [cli versions port public-key]
  (when-not (and (integer? port) (<= 1 port 65535))
    (throw (ex-info "RT_PORT must be in 1..65535" {})))
  (when (str/blank? public-key)
    (throw (ex-info "Missing Ed25519 public key. Set RT_PUBKEY." {})))
  (let [address (str "127.0.0.1:" port)]
    (println "Checking UDP" address)
    ;; A single unfiltered scan returns success if ANY version worked.
    (let [results (mapv #(probe! cli address public-key %) versions)
          passed (count (filter true? results))]
      (println passed "of" (count versions) "versions passed")
      (= passed (count versions)))))

(defn- check-temporary! [cli versions]
  (let [kp (sign/gen-ed25519-kp)
        pub (:b64 (sign/format-public-key (.getPublic kp)))]
    (reset! core/cert (keys/mint-verified-certificate
                       (.getPrivate kp) pub core/online-key-lifetime-secs))
    ;; Bind once and discover the assigned port, avoiding a free-port race.
    (let [receiver (udp/run-server! "127.0.0.1" 0)]
      (with-open [ch (:channel receiver)]
        (let [stop! (core/launch-pipeline! receiver)]
          (try
            (check-server! cli versions (.getPort (.getLocalAddress ch)) pub)
            (finally (stop!))))))))

(defn -main [cli mode]
  (let [ok? (try
              (config/load! [])
              (let [versions (selected-versions (System/getenv "RT_VERSIONS"))]
                (case mode
                  "predeploy" (check-temporary! cli versions)
                  "predeploy-running"
                  (check-server! cli versions
                                 (parse-long (or (System/getenv "RT_PORT") "2002"))
                                 (or (System/getenv "RT_PUBKEY")
                                     (:b64 (keys/read-longterm-public-key))))))
              (catch Exception e
                (binding [*out* *err*] (println "Interop check failed." (ex-message e)))
                false)
              (finally (shutdown-agents)))]
    (when-not ok? (System/exit 1))))

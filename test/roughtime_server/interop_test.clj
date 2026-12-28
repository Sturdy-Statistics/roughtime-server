(ns roughtime-server.interop-test
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.config :as protocol-config]
            [roughtime-server.interop :as interop]))

(deftest version-selection
  (let [required ["Google" "v1" "draft-01" "draft-02" "draft-03" "draft-04" "draft-06"
                  "draft-08" "draft-09" "draft-10" "draft-11" "draft-12"]]
    (is (= required (interop/selected-versions nil)))
    (testing "A stale protocol dependency cannot silently skip the strict v1 probe"
      (with-redefs [protocol-config/supported-versions (remove #{1} protocol-config/supported-versions)]
        (is (= required (interop/selected-versions nil)))
        (is (= ["Google"] (interop/selected-versions "Google"))))))
  (is (= ["draft-02" "Google"] (interop/selected-versions " draft-02  Google ")))
  (doseq [selection ["" " " "draft-07" "draft-08 unknown"]]
    (is (thrown? clojure.lang.ExceptionInfo (interop/selected-versions selection)))))

;; Only the CLI fields consumed by the checker. Unit tests never open sockets.
(def verified
  {:exit 0 :err ""
   :out (str "=== Forced Version: draft-ietf-ntp-roughtime-14+ (TYPE) ===\n"
             "Amplification:   ok (reply 456, request 1036)\n"
             "=== Verified Result ===\n"
             "Midpoint:        2026-12-26T10:00:00Z\n"
             "Radius:          10s\n"
             "Local time:      2026-12-26T10:00:00.120Z\n\n"
             "=== Signed Response ===\n")})

(deftest forced-version-flags
  (doseq [version ["v1" "Google" "draft-12"]]
    (testing version
      (let [command (atom nil)]
        (with-redefs [shell/sh (fn [& args]
                                 (reset! command args)
                                 {:exit 1 :out "" :err "offline"})]
          (with-out-str (#'interop/probe! "debug" "127.0.0.1:2002" "key" version)))
        (is (some #{["-ver" version]} (partition 2 1 @command)))
        (is (= (not= version "v1") (boolean (some #{"-flex"} @command))))))))

(deftest verified-result
  (is (nil? (interop/check-result "draft-12" verified)))
  (is (some? (interop/check-result "draft-12" (assoc verified :exit 1))))
  (is (some? (interop/check-result "draft-08" (assoc verified :out ""))))
  (testing "Verification alone cannot establish time units, freshness or UDP size"
    (doseq [[original broken] [["10s" "10µs"]
                               ["10:00:00Z" "10:01:00Z"]
                               ["10:00:00Z" "invalid"]
                               ["ok" "VIOLATED"]
                               ["14+ (TYPE)" "12/13 (no TYPE)"]]]
      (is (some? (interop/check-result "draft-12"
                                      (update verified :out str/replace original broken))))))
  (testing "An untyped fallback can cause an exit code of zero after a failed TYPE probe"
    (let [fallback (update verified :out str/replace "Amplification:"
                           "Probe error: timeout\n=== Forced Version: 12/13 (no TYPE) ===\nAmplification:")]
      (is (= "timeout" (interop/check-result "draft-12" fallback))))))

(deftest strict-rfc-probe
  (let [rfc (update verified :out str/replace "draft-ietf-ntp-roughtime-14+ (TYPE)" "RFC 10049 v1")]
    (is (nil? (interop/check-result "v1" rfc)))
    (is (some? (interop/check-result "v1" verified)) "A verified draft is insufficient")
    (is (some? (interop/check-result "v1" (update rfc :out str/replace "RFC 10049 v1" ""))))
    (is (some? (interop/check-result "v1" (assoc rfc :exit 1))))))

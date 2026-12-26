(ns roughtime-server.interop-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [roughtime-server.interop :as interop]))

(deftest version-selection
  (is (= ["Google" "draft-01" "draft-02" "draft-03" "draft-04" "draft-06"
          "draft-08" "draft-09" "draft-10" "draft-11" "draft-12"]
         (interop/selected-versions nil)))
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

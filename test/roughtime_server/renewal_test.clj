(ns roughtime-server.renewal-test
  (:require [chime.core :as chime]
            [clojure.test :refer [deftest is]]
            [roughtime-protocol.server :as protocol]
            [roughtime-protocol.util :as u]
            [roughtime-server.config :as config]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.schedules :as schedules]
            [roughtime-server.stats :as stats]
            [taoensso.telemere :as t])
  (:import (java.time Instant)))

;; Run the actual weekly callback. Each timed deref simulates an hour passing
;; or the service stopping, without making a scheduler thread sleep in tests.
(defn- run-renewal [stop-during-wait?]
  (let [callbacks (atom [])
        closed (atom 0)
        attempts (atom 0)
        waits (atom [])
        stopped (atom false)
        termination (reify
                      clojure.lang.IPending
                      (isRealized [_] @stopped)
                      clojure.lang.IBlockingDeref
                      (deref [_ ms timeout-value]
                        (swap! waits conj [ms (:id @core/cert)])
                        (if stop-during-wait?
                          (do (reset! stopped true) nil)
                          timeout-value)))]
    (with-redefs [core/cert (atom {:id :original :validity-micros [0 Long/MAX_VALUE]})
                  keys/check-cert-expiration (constantly {:expires-in "1d"})
                  keys/mint-certificate (fn [_]
                                          (if (<= (swap! attempts inc) 2)
                                            (throw (ex-info "mint failed" {}))
                                            {:id :renewed :validity-micros [0 Long/MAX_VALUE]}))
                  chime/chime-at (fn [_ callback]
                                   (swap! callbacks conj callback)
                                   (reify java.lang.AutoCloseable
                                     (close [_] (swap! closed inc))))]
      (let [{:keys [signals error]}
            (t/with-signals :trap
              (let [stop! (schedules/start-key-rotators!
                           {:termination termination
                            :install-new-cert! (fn [_] (core/install-new-cert!))
                            :rotate-bailey! (fn [_])})
                    weekly! (first @callbacks)]
                (weekly! Instant/EPOCH)
                ;; A successful renewal must leave the normal schedule intact.
                (weekly! (.plusSeconds Instant/EPOCH (* 7 86400)))
                (stop!)))]
        {:error error :attempts @attempts :waits @waits :cert (:id @core/cert) :closed @closed
         :failures (filterv #(= ::schedules/renewal-failed (:id %)) signals)}))))

(deftest retry-failed-weekly-renewal-until-success
  (let [{:keys [error attempts waits cert failures closed]} (run-renewal false)]
    (is (nil? error))
    (is (= [[3600000 :original] [3600000 :original]] waits))
    (is (= 4 attempts))
    (is (= :renewed cert))
    (is (= [:error :error] (mapv :level failures)))
    (is (= 2 closed))))

(deftest shutdown-cancels-pending-and-future-retries
  (let [{:keys [error attempts waits cert closed]} (run-renewal true)]
    (is (nil? error))
    (is (= [[3600000 :original]] waits))
    (is (= 1 attempts))
    (is (= :original cert))
    (is (= 2 closed))))

(deftest signing-requires-an-active-certificate
  (let [start 1700000000123456
        end 1700691200000000
        now (atom start)
        calls (atom 0)
        packet (byte-array 1)]
    (with-redefs [core/cert (atom {:validity-micros [start end]})
                  u/now-micros (fn ^long [] @now)
                  config/config (constantly (config/parse! []))
                  protocol/respond (fn [_]
                                     (swap! calls inc)
                                     {:replies [packet] :rejected 0 :response-failed 0})
                  protocol/batch-respond (fn [packets _ _]
                                           (swap! calls inc)
                                           {:replies packets :rejected 0 :response-failed 0})]
      (doseq [us [start (dec end)]]
        (reset! now us)
        (is (= [packet] (core/respond [packet])))
        (is (= [packet packet] (core/respond [packet packet]))))
      (reset! calls 0)
      (doseq [us [(dec start) end (inc end)]]
        (reset! now us)
        (is (= [nil] (core/respond [packet])))
        (is (= [nil nil] (core/respond [packet packet]))))
      (is (zero? @calls))
      ;; The previous certificate's deadline cannot invalidate its replacement.
      (reset! core/cert {:validity-micros [(dec end) (+ end 1000000)]})
      (is (= [packet] (core/respond [packet]))))))

(deftest discard-replies-that-cross-the-deadline
  ;; A valid midpoint can still be followed by expiry before the batch finishes.
  (let [now (atom 99)
        counters (stats/counters)
        packet (byte-array 1)]
    (with-redefs [core/cert (atom {:validity-micros [0 100]})
                  u/now-micros (fn ^long [] @now)
                  config/config (constantly (config/parse! []))
                  protocol/respond (fn [_]
                                     (reset! now 100)
                                     {:replies [packet] :rejected 0 :response-failed 0})
                  protocol/batch-respond (fn [_ _ _]
                                           (reset! now 100)
                                           {:replies [packet nil] :rejected 1 :response-failed 0})]
      (is (= [nil] (core/respond [packet])))
      (reset! now 99)
      (is (= [nil nil] (core/respond [packet packet] counters)))
      (is (= [0 2] ((juxt :rejected :response-failed) (stats/snapshot counters)))))))

(deftest renewal-checks-the-current-certificate-at-installation
  ;; The replacement is valid in every case. Move the clock during minting
  ;; so the original certificate's window determines whether we can swap.
  (doseq [[finish stage] [[99  :certificate-not-yet-valid]
                          [100 nil]
                          [199 nil]
                          [200 :certificate-expired]]]
    (let [original {:validity-micros [100 200]}
          replacement {:validity-micros [99 299]}
          now (atom 150)
          termination (promise)]
      (with-redefs [core/cert (atom original)
                    u/now-micros (fn ^long [] @now)
                    keys/check-cert-expiration (constantly {:expires-in "0s"})
                    keys/mint-certificate (fn [_] (reset! now finish) replacement)]
        (let [{:keys [error]} (t/with-signals :trap (core/install-new-cert!))]
          (if stage
            (do (is (instance? clojure.lang.ExceptionInfo error))
                (is (identical? original @core/cert)))
            (do (is (nil? error))
                (is (identical? replacement @core/cert))))
          (#'core/check-certificate! termination)
          (is (= stage (:stage (deref termination 0 nil)))))))))

(deftest invalid-replacement-cannot-displace-a-valid-certificate
  (doseq [window [[99 200] [0 98] nil]]
    (let [original {:validity-micros [0 100]}]
      (with-redefs [core/cert (atom original)
                    u/now-micros (fn ^long [] 98)
                    keys/check-cert-expiration (constantly {:expires-in "0s"})
                    keys/mint-certificate (constantly {:validity-micros window})]
        (let [{:keys [error]} (t/with-signals :trap (core/install-new-cert!))]
          (is (instance? clojure.lang.ExceptionInfo error))
          (is (identical? original @core/cert)))))))

(deftest expiry-check-follows-the-active-key
  (let [now (atom 99)
        termination (promise)]
    (with-redefs [core/cert (atom {:validity-micros [0 100]})
                  u/now-micros (fn ^long [] @now)]
      (is (= 1 (#'core/check-certificate! termination)))
      (reset! core/cert {:validity-micros [99 200]})
      (reset! now 100)
      (is (= 100 (#'core/check-certificate! termination)))
      (is (not (realized? termination)))
      (reset! now 201)
      (is (= :certificate-expired (:stage (#'core/await-termination termination))))
      (reset! now 98)
      (is (= :certificate-not-yet-valid (:stage (#'core/await-termination (promise))))))))

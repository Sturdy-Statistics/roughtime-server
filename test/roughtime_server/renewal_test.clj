(ns roughtime-server.renewal-test
  (:require [chime.core :as chime]
            [clojure.test :refer [deftest is]]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [roughtime-server.schedules :as schedules]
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
                        (swap! waits conj [ms @core/cert])
                        (if stop-during-wait?
                          (do (reset! stopped true) nil)
                          timeout-value)))]
    (with-redefs [core/cert (atom :original)
                  keys/check-cert-expiration (constantly {:expires-in "1d"})
                  keys/mint-certificate (fn [_]
                                          (if (<= (swap! attempts inc) 2)
                                            (throw (ex-info "mint failed" {}))
                                            :renewed))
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
        {:error error :attempts @attempts :waits @waits :cert @core/cert :closed @closed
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

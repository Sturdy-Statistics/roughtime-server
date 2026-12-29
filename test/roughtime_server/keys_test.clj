(ns roughtime-server.keys-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-protocol.cert :as cert]
            [roughtime-protocol.config :as protocol-config]
            [roughtime-protocol.p384 :as p384]
            [roughtime-protocol.server :as protocol]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.srv :as srv]
            [roughtime-protocol.util :as u]
            [roughtime-server.core :as core]
            [roughtime-server.keys :as keys]
            [taoensso.telemere :as t]))

(defn- at-second [now f]
  (with-redefs [u/now-seconds (fn ^long [] now)
                u/now-micros (fn ^long [] (* now 1000000))]
    (f)))

(defn- eight-day-delegation []
  (let [lt (sign/gen-ed25519-kp)]
    (at-second 1700000000
      #(protocol/mint-new-certificate-map (.getPrivate lt) {:expires-in-seconds 691200}))))

(deftest srv-bound-to-verified-long-term-identity
  (let [lt (sign/gen-ed25519-kp)
        raw (sign/public-key->raw-pub32 (.getPublic lt))
        expected (srv/srv-value raw)
        issue #(keys/mint-verified-certificate (.getPrivate lt) (u/bytes->b64 raw) 3600)
        current (issue)
        renewed (issue)]
    (is (not= (:online-prv!! current) (:online-prv!! renewed)))
    (is (u/bytes= expected (:srv current)))
    (is (u/bytes= expected (:srv renewed)))
    (testing "verification preserves the signing window supplied by the protocol"
      (let [shorter (update (:validity-micros current) 1 dec)]
        (with-redefs [protocol/mint-new-certificate-map
                      (constantly (assoc current :validity-micros shorter))]
          (is (= shorter (:validity-micros (issue)))))))
    (testing "a missing or mismatched selector cannot be installed even if the delegation verifies"
      (doseq [invalid [(dissoc current :srv) (assoc current :srv (byte-array 32))]]
        (with-redefs [protocol/mint-new-certificate-map (constantly invalid)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SRV" (issue))))))))

(deftest selects-the-certificate-and-its-wire-version
  (let [version protocol-config/fiducial-version
        packet (byte-array 1)]
    (with-redefs [cert/check-cert-expiration (fn [bs & [opts]] [bs opts])]
      (is (= [packet {:version version}]
             (keys/check-cert-expiration {version packet :online-prv!! :unused}))))))

(deftest expiration-relative-to-server-clock
  (let [old (eight-day-delegation)]
    (doseq [[now remaining] [[1700604800 "1d"] [1700691200 "0s"] [1700691201 "-1s"]]]
      (testing remaining
        (is (= {:now now :exp 1700691200 :expires-in remaining}
               (at-second now #(keys/check-cert-expiration old))))))))

(deftest first-install-and-weekly-rotation
  (let [old (eight-day-delegation)
        replacement {:new true :srv (:srv old) :validity-micros [0 Long/MAX_VALUE]}]
    (with-redefs [core/cert (atom nil)
                  keys/mint-certificate (constantly old)]
      (let [{:keys [signals error]} (at-second 1700000000
                                      #(t/with-signals :trap (core/install-new-cert!)))]
        (is (nil? error))
        (is (= [::core/cert-install] (mapv :id signals))))
      (with-redefs [keys/mint-certificate (constantly replacement)]
        (let [{:keys [signals error]} (at-second 1700604800
                                        #(t/with-signals :trap (core/install-new-cert!)))]
          (is (nil? error))
          (is (identical? replacement @core/cert))
          (is (= [::core/cert-exp ::core/cert-install] (mapv :id signals)))
          (is (= "1d" (get-in signals [0 :data :expires-in]))))))))

(deftest p384-weekly-renewal
  (let [lt (p384/gen-key-pair)
        mint #(protocol/mint-p384-certificate-map lt {:expires-in-seconds 691200})
        old (at-second 1700000000 mint)]
    (with-redefs [core/cert (atom old)
                  keys/mint-certificate (fn [_] (mint))]
      (let [{:keys [signals error]} (at-second 1700604800
                                      #(t/with-signals :trap (core/install-new-cert!)))]
        (is (nil? error))
        (is (= [::core/cert-exp ::core/cert-install] (mapv :id signals)))
        (is (= "1d" (get-in signals [0 :data :expires-in])))
        (is (u/bytes= (:srv old) (:srv @core/cert)))
        (is (not= (:online-prv!! old) (:online-prv!! @core/cert)))))))

(deftest renewal-cannot-switch-long-term-identities
  (let [p #(protocol/mint-p384-certificate-map (p384/gen-key-pair))
        ed #(protocol/mint-new-certificate-map (.getPrivate (sign/gen-ed25519-kp)))]
    (doseq [[old replacement] [[(p) (p)] [(p) (ed)] [(ed) (ed)]]]
      (with-redefs [core/cert (atom old) keys/mint-certificate (constantly replacement)]
        (let [{:keys [error]} (t/with-signals :trap (core/install-new-cert!))]
          (is (= "Long-term identity changed during renewal" (some-> error ex-message)))
          (is (identical? old @core/cert)))))))

(deftest expiration-is-reported-even-if-replacement-fails
  (let [old (eight-day-delegation)
        failure (ex-info "mint failed" {})]
    (with-redefs [core/cert (atom old)
                  keys/mint-certificate (fn [_] (throw failure))]
      (let [{:keys [signals error]} (at-second 1700604800
                                      #(t/with-signals :trap (core/install-new-cert!)))]
        (is (identical? failure error))
        (is (identical? old @core/cert))
        (is (= [::core/cert-exp] (mapv :id signals)))
        (is (= {:now 1700604800 :exp 1700691200 :expires-in "1d"}
               (:data (first signals))))))))

(deftest unreadable-expiration-does-not-block-replacement
  ;; Reporting decodes the wire certificate independently of the cached window.
  (doseq [old [{:online-prv!! :unused}
               {protocol-config/fiducial-version (byte-array 1)}]]
    (let [replacement {:new true :validity-micros [0 Long/MAX_VALUE]}]
      (with-redefs [core/cert (atom (assoc old :validity-micros [0 Long/MAX_VALUE]))
                    keys/mint-certificate (constantly replacement)]
        (let [{:keys [signals error]} (t/with-signals :trap (core/install-new-cert!))]
          (is (nil? error))
          (is (identical? replacement @core/cert))
          (is (= [::core/cert-exp-failed ::core/cert-install] (mapv :id signals)))
          (is (= :warn (:level (first signals)))))))))

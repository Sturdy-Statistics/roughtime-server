(ns roughtime-server.secrets-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.util Base64)))

(def ^:private password "staged/password.bytes")
(def ^:private offline "staged/OFFLINE_backup_keychain.enc")
(def ^:private public "resources/tempel_server_keys/backup_pub.key")
(def ^:private credential "etc/password.bytes.cred")
(def ^:private original "0123456789abcdef0123456789abcdef")

(defn- put! [dir path value]
  (let [file (fs/file dir path)]
    (fs/create-dirs (fs/parent file))
    (spit file value)))

(defn- command! [dir name body]
  (put! dir name (str "#!/bin/bash\nset -eu\n" body "\n"))
  (fs/set-posix-file-permissions (fs/path dir name) "rwx------"))

;; Exercise the real Makefile in a disposable checkout. Nothing touches the
;; host credential store, needs root, or depends on a TPM.
(defn- with-checkout [check!]
  (fs/with-temp-dir [dir]
    (command! dir "sudo"
              "case \"$1\" in
                 install) mkdir -p \"${@: -1}\" ;;
                 test|cmp|chmod|systemd-creds|mktemp|mv|ln|rm|rmdir) \"$@\" ;;
                 *) exit 99 ;;
               esac")
    (command! dir "systemd-creds"
              "case \"$1\" in
                 encrypt) cp \"${@: -2:1}\" \"${@: -1}\" ;;
                 decrypt)
                   if test -e fail-round-trip; then echo wrong; else cat \"${@: -2:1}\"; fi ;;
                 *) exit 99 ;;
               esac")
    (command! dir "clojure"
              "case \"$1\" in
                 -X:make-backup-key)
                   echo offline > staged/OFFLINE_backup_keychain.enc
                   echo public > resources/tempel_server_keys/backup_pub.key ;;
                 -M:recovery)
                   echo \"$*\" >> calls
                   test \"$*\" = '-M:recovery verify staged trusted'
                   test \"$(cat staged/password.bytes)\" = '0123456789abcdef0123456789abcdef' ;;
                 *) exit 99 ;;
               esac")
    (let [repo (str (fs/absolutize "."))
          run! (fn [& args]
                 (apply shell/sh "make" "-I" repo "-f" (str repo "/bootstrap.mk")
                        "SECRETS_DIR=staged" "DEST_DIR=etc" "ARTIFACTS_DIR=artifacts"
                        (concat args [:dir (str dir)
                                      :env {"PATH" (str dir ":/usr/bin:/bin")}])))]
      (check! dir run!))))

(deftest provision-once-and-display-the-password
  (with-checkout
    (fn [dir run!]
      (let [{:keys [exit out err]} (run! "secrets")]
        (is (zero? exit) err)
        (when (zero? exit)
          (let [pw (fs/read-all-bytes (fs/path dir password))]
            (is (= 32 (alength ^bytes pw)))
            (is (str/includes? out (.encodeToString (Base64/getEncoder) pw)))
            (is (= (seq pw) (seq (fs/read-all-bytes (fs/path dir credential))))))
          (is (fs/exists? (fs/path dir public)))
          (is (fs/exists? (fs/path dir offline)))
          (is (zero? (:exit (run! "verify-secrets"))))
          (is (pos? (:exit (run! "secrets" "FORCE=1")))))))))

(deftest refuse-partial-provisioning
  (doseq [path [public offline credential "artifacts/longterm.prv.bytes"
                "artifacts/longterm.pub" "artifacts/bailey-keychain.encrypted"]]
    (testing path
      (with-checkout
        (fn [dir run!]
          (put! dir path "original")
          (is (pos? (:exit (run! "secrets" "FORCE=1"))))
          (is (= "original" (slurp (fs/file dir path))))
          (is (not (fs/exists? (fs/path dir password)))))))))

(defn- stage! [dir]
  (doseq [path ["staged/longterm.pub" "staged/longterm.prv.bytes"
                "staged/bailey-keychain.encrypted" "staged/backup_pub.key" public]]
    (put! dir path "restored"))
  (put! dir credential "existing"))

(deftest recovery-must-never-generate-a-password
  (doseq [target ["reseal-secrets" "overwrite-secrets"]]
    (with-checkout
      (fn [dir run!]
        (stage! dir)
        (is (pos? (:exit (run! target "FORCE=1" "EXPECTED_PUBKEY=trusted"))))
        (is (not (fs/exists? (fs/path dir password))))
        (is (not (fs/exists? (fs/path dir offline))))
        (is (= "existing" (slurp (fs/file dir credential))))))))

(deftest validate-before-resealing-even-with-a-stale-stamp
  (with-checkout
    (fn [dir run!]
      (stage! dir)
      (let [reseal! #(run! "reseal-secrets" "EXPECTED_PUBKEY=trusted")]
        (put! dir password "short")
        (is (pos? (:exit (reseal!))))
        (put! dir password original)
        (is (pos? (:exit (run! "reseal-secrets"))))
        (put! dir public "mismatch")
        (is (pos? (:exit (reseal!))))
        (is (not (fs/exists? (fs/path dir "calls"))))
        (put! dir public "restored")
        (put! dir password (str/reverse original))
        (is (pos? (:exit (reseal!))))
        (is (fs/exists? (fs/path dir "calls")))
        (is (= "existing" (slurp (fs/file dir credential))))
        (put! dir password original)
        (put! dir ".installed/roughtime/password.bytes.cred.stamp" "")
        (let [{:keys [exit out err]} (reseal!)]
          (is (zero? exit) err)
          (is (not (str/includes? out "Password in base64")))
          (is (= original (slurp (fs/file dir credential))))
          (is (not (fs/exists? (fs/path dir offline)))))))))

(deftest failed-round-trip-preserves-the-installed-credential
  (with-checkout
    (fn [dir run!]
      (stage! dir)
      (put! dir password original)
      (put! dir "fail-round-trip" "")
      (is (pos? (:exit (run! "reseal-secrets" "EXPECTED_PUBKEY=trusted"))))
      (is (= "existing" (slurp (fs/file dir credential))))
      (is (= ["password.bytes.cred"] (mapv fs/file-name (fs/list-dir (fs/path dir "etc"))))))))

(deftest staged-password-must-match-the-installed-identity
  (with-checkout
    (fn [dir run!]
      (stage! dir)
      (put! dir password original)
      (let [reseal! #(run! "reseal-secrets" "EXPECTED_PUBKEY=trusted")]
        (doseq [file ["longterm.pub" "longterm.prv.bytes"]]
          (put! dir (str "artifacts/" file) "restored"))
        (put! dir "artifacts/bailey-keychain.encrypted" "still uses the previous password")
        (is (pos? (:exit (reseal!))))
        (is (= "existing" (slurp (fs/file dir credential))))
        (put! dir "artifacts/bailey-keychain.encrypted" "restored")
        (is (zero? (:exit (reseal!))))))))

(deftest show-recovery-command-in-bootstrap-help
  (with-checkout
    (fn [_ run!]
      (is (str/includes? (:out (run! "help")) "reseal-secrets")))))

(deftest never-clean-an-overridden-backup-directory
  (with-checkout
    (fn [dir run!]
      (put! dir password original)
      (is (pos? (:exit (run! "clean-secrets"))))
      (is (fs/exists? (fs/path dir password))))))

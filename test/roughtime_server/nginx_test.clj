(ns roughtime-server.nginx-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

;; Run the installer in a private nginx tree. Simulate nginx -T's file
;; headers and reject any attempt to start or reload a system service.
(defn- with-nginx [check!]
  (fs/with-temp-dir [dir]
    (let [sudo (fs/file dir "sudo")
          stream (fs/create-dir (fs/path dir "stream.conf.d"))
          proxy (fs/file stream "roughtime_serve.conf")
          run! (fn [target]
                 (shell/sh "make" "-f" "bootstrap.mk" (str "NGINXDIR=" dir) target
                           :env {"PATH" (str dir ":/usr/bin:/bin") "ROOT" (str dir)}))]
      (spit sudo "#!/bin/bash
set -eu
case $1 in
  install) cp \"${@: -2:1}\" \"${@: -1}\" ;;
  nginx)
    test \"$2\" = -T
    if grep -q 'include' \"$ROOT/nginx.conf\"; then
      for file in \"$ROOT\"/stream.conf.d/*.conf; do
        echo \"# configuration file $file:\"
        cat \"$file\"
      done
    fi
    test ! -e \"$ROOT/invalid\" ;;
  *) exit 99 ;;
esac\n")
      (fs/set-posix-file-permissions sudo "rwx------")
      (spit (fs/file dir "nginx.conf") (str "stream {\n  include " stream "/*.conf;\n}\n"))
      (check! dir proxy run!))))

(defn- listeners [file]
  (mapv second (re-seq #"(?m)^\s*listen\s+([^;]+);" (slurp file))))

(deftest install-udp-listeners
  (with-nginx
    (fn [dir proxy run!]
      (let [{:keys [exit err]} (run! "nginx-config")]
        (is (zero? exit) err)
        (is (= ["2002 udp reuseport" "5319 udp reuseport"] (listeners proxy))))
      ;; A newer two-port installation must not win by timestamp.
      (let [{:keys [exit err]} (run! "nginx-config-p384")]
        (is (zero? exit) err)
        (is (= ["5319 udp reuseport"] (listeners proxy)))
        (is (= #{"00-json_stream_log.conf" "roughtime_serve.conf"}
               (set (map fs/file-name (fs/list-dir (fs/path dir "stream.conf.d"))))))
        (is (= (slurp "conf/json_stream.conf")
               (slurp (fs/file dir "stream.conf.d/00-json_stream_log.conf"))))
        (doseq [setting ["proxy_pass 127.0.0.1:12002;" "proxy_responses 1;"
                         "proxy_timeout 2s;" "proxy_connect_timeout 2s;" "json_stream"]]
          (is (str/includes? (slurp proxy) setting) setting))))))

(deftest require-validated-and-loaded-snippets
  (with-nginx
    (fn [dir _ run!]
      (spit (fs/file dir "invalid") "")
      (is (pos? (:exit (run! "nginx-config-p384"))))
      (fs/delete (fs/path dir "invalid"))
      (spit (fs/file dir "nginx.conf") "stream { }\n")
      (let [{:keys [exit err]} (run! "nginx-config-p384")]
        (is (pos? exit))
        (is (str/includes? err "include"))))))

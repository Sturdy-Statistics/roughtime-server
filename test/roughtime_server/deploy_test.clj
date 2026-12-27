(ns roughtime-server.deploy-test
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- dry-run [target]
  ;; A dry run never creates the build stamp. Use an existing file instead.
  (shell/sh "make" "-n" "-f" "server.mk" "INSTALLED_STAMP=server.mk" target))

(deftest first-install-requires-explicit-provisioning
  (let [help (:out (shell/sh "make" "-f" "server.mk" "help"))
        {:keys [exit out err]} (dry-run "server")]
    (is (str/includes? help "DEPLOY.md"))
    (is (pos? exit))
    (is (re-find #"DEPLOY\.md.*install-jar.*--provision-identity.*server-enable" err))
    (is (str/includes? err "RECOVERY.md"))
    (is (not (re-find #"git fetch|clojure|sudo|systemctl" out)))))

(deftest existing-identities-never-require-provisioning
  ;; Recovery installs the JAR and enables the service in separate steps.
  (doseq [target ["install-jar" "server-enable" "deploy"]]
    (let [{:keys [exit out err]} (dry-run target)]
      (is (zero? exit) err)
      (is (not (str/includes? out "--provision-identity")) target))))

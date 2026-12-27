(ns roughtime-server.supervision)

;; All critical stages share one promise. The first exit wins, including a
;; deliberate stop (nil). Only the main thread handles process termination.
(defn exited! [termination stage cause]
  (when termination
    (deliver termination {:stage stage :cause cause}))
  ;; core.async uses the exception handler's return value as replacement data.
  nil)

(defn run-stage!
  "Report a thrown error or an unexpected return before closing downstream
  channels. Standalone stages without a supervisor keep their usual behavior."
  [termination stage run!]
  (if termination
    (let [cause (try (run!) nil (catch Throwable ex ex))]
      (exited! termination stage cause))
    (run!)))

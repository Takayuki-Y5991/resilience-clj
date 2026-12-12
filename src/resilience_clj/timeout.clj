(ns resilience-clj.timeout
  (:require [resilience-clj.rejected :as rejected])
  (:import [java.util.concurrent ExecutionException]))

;; ---------------------------------------------------------------------------
;; Defaults
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:timeout-ms 5000})

(def ^:private timed-out (Object.))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn wrap
  "Wrap function f with a timeout.
   Returns {:resilience/rejected :timeout} if f does not complete
   within timeout-ms. Uses future + deref; no core.async required.
   Exceptions thrown by f are re-thrown as-is (unwrapped from the
   future's ExecutionException), so ex-data etc. are preserved.
   Note: on timeout the future is cancelled via thread interrupt; if f
   does not respond to interruption, its thread keeps running until f
   returns on its own.
   opts:
     :timeout-ms — timeout in ms (default: 5000)"
  [f opts]
  (let [config (merge defaults opts)]
    (fn [& args]
      (let [fut    (future (apply f args))
            result (try
                     (deref fut (:timeout-ms config) timed-out)
                     (catch ExecutionException e
                       (throw (or (.getCause e) e))))]
        (if (identical? result timed-out)
          (do (future-cancel fut)
              (rejected/reject :timeout))
          result)))))

(ns resilience-clj.timeout
  (:require [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; Defaults
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:timeout-ms 5000})

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn wrap
  "Wrap function f with a timeout.
   Returns {:resilience/rejected :timeout} if f does not complete
   within timeout-ms. Uses future + deref; no core.async required.
   opts:
     :timeout-ms — timeout in ms (default: 5000)"
  [f opts]
  (let [config (merge defaults opts)]
    (fn [& args]
      (let [fut    (future (apply f args))
            result (deref fut (:timeout-ms config) ::timed-out)]
        (if (= result ::timed-out)
          (do (future-cancel fut)
              (rejected/reject :timeout))
          result)))))

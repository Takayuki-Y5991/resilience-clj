(ns resilience-clj.retry
  (:require [clojure.core.async :as async]))

;; ---------------------------------------------------------------------------
;; Defaults
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:max-attempts   3
   :backoff-ms     1000
   :backoff-factor 2
   :jitter         0.1
   :retry?         (constantly false)})

;; ---------------------------------------------------------------------------
;; Internal: backoff calculation
;; ---------------------------------------------------------------------------

(defn- calc-backoff-ms
  "Calculate backoff duration for the given attempt (0-indexed).
   base * factor^attempt with jitter applied."
  [{:keys [backoff-ms backoff-factor jitter]} attempt]
  (let [base-delay (* backoff-ms (Math/pow backoff-factor attempt))
        jitter-range (* base-delay jitter)
        jitter-val (if (pos? jitter-range)
                     (* jitter-range (- (* 2 (Math/random)) 1))
                     0.0)]
    (max 0 (long (+ base-delay jitter-val)))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn wrap
  "Wrap function f with synchronous retry.
   opts:
     :max-attempts   — maximum number of attempts (default: 3)
     :backoff-ms     — initial backoff in ms (default: 1000)
     :backoff-factor — exponential backoff multiplier (default: 2)
     :jitter         — jitter coefficient 0.0-1.0 (default: 0.1)
     :retry?         — return-value-based retry predicate (default: (constantly false))"
  [f opts]
  (let [config (merge defaults opts)]
    (fn [& args]
      (loop [attempt 0
             last-exception nil
             last-result    nil]
        (if (>= attempt (:max-attempts config))
          (if last-exception
            (throw last-exception)
            last-result)
          (let [[result exception]
                (try
                  [(apply f args) nil]
                  (catch Exception e
                    [nil e]))]
            (cond
              exception
              (if (< (inc attempt) (:max-attempts config))
                (do (Thread/sleep (calc-backoff-ms config attempt))
                    (recur (inc attempt) exception nil))
                (throw exception))

              ((:retry? config) result)
              (if (< (inc attempt) (:max-attempts config))
                (do (Thread/sleep (calc-backoff-ms config attempt))
                    (recur (inc attempt) nil result))
                result)

              :else
              result)))))))

(defn wrap-async
  "Wrap function f with asynchronous retry. Returns a core.async channel.
   Uses async/timeout inside a go-block, safe for use within go-blocks.
   opts are the same as wrap."
  [f opts]
  (let [config (merge defaults opts)]
    (fn [& args]
      (async/go-loop [attempt 0
                      last-exception nil
                      last-result    nil]
        (if (>= attempt (:max-attempts config))
          (or last-exception last-result)
          (let [[result exception]
                (try
                  [(apply f args) nil]
                  (catch Exception e
                    [nil e]))]
            (cond
              exception
              (if (< (inc attempt) (:max-attempts config))
                (do (async/<! (async/timeout (calc-backoff-ms config attempt)))
                    (recur (inc attempt) exception nil))
                exception)

              ((:retry? config) result)
              (if (< (inc attempt) (:max-attempts config))
                (do (async/<! (async/timeout (calc-backoff-ms config attempt)))
                    (recur (inc attempt) nil result))
                result)

              :else
              result)))))))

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
;; Internal
;; ---------------------------------------------------------------------------

(defn- validate-config!
  [config]
  (when-not (and (integer? (:max-attempts config)) (pos? (:max-attempts config)))
    (throw (ex-info ":max-attempts must be a positive integer"
                    {:max-attempts (:max-attempts config)}))))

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

(defn- attempt-call
  "Call f with args. Returns [result nil] on success, [nil exception] on throw."
  [f args]
  (try
    [(apply f args) nil]
    (catch Exception e
      [nil e])))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn wrap
  "Wrap function f with synchronous retry.
   opts:
     :max-attempts   — maximum number of attempts, >= 1 (default: 3)
     :backoff-ms     — initial backoff in ms (default: 1000)
     :backoff-factor — exponential backoff multiplier (default: 2)
     :jitter         — jitter coefficient 0.0-1.0 (default: 0.1)
     :retry?         — return-value-based retry predicate (default: (constantly false))"
  [f opts]
  (let [config (merge defaults opts)]
    (validate-config! config)
    (fn [& args]
      (loop [attempt 0]
        (let [[result exception] (attempt-call f args)
              last? (>= (inc attempt) (:max-attempts config))]
          (cond
            exception
            (if (or last? (instance? InterruptedException exception))
              (throw exception)
              (do (Thread/sleep (calc-backoff-ms config attempt))
                  (recur (inc attempt))))

            ((:retry? config) result)
            (if last?
              result
              (do (Thread/sleep (calc-backoff-ms config attempt))
                  (recur (inc attempt))))

            :else
            result))))))

(defn wrap-async
  "Wrap function f with asynchronous retry. Returns a core.async channel
   that yields the result — or, when retries are exhausted by exceptions,
   the last Exception object as a value (it is NOT re-thrown; check with
   `(instance? Throwable result)`).
   f is executed on a dedicated thread via async/thread, so blocking
   functions are safe to wrap. Backoff uses async/timeout and never blocks
   the go dispatch pool, so the returned channel is safe to consume from
   go-blocks.
   opts are the same as wrap."
  [f opts]
  (let [config (merge defaults opts)]
    (validate-config! config)
    (fn [& args]
      (async/go-loop [attempt 0]
        (let [[result exception] (async/<! (async/thread (attempt-call f args)))
              last? (>= (inc attempt) (:max-attempts config))]
          (cond
            exception
            (if (or last? (instance? InterruptedException exception))
              exception
              (do (async/<! (async/timeout (calc-backoff-ms config attempt)))
                  (recur (inc attempt))))

            ((:retry? config) result)
            (if last?
              result
              (do (async/<! (async/timeout (calc-backoff-ms config attempt)))
                  (recur (inc attempt))))

            :else
            result))))))

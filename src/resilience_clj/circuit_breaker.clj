(ns resilience-clj.circuit-breaker
  (:refer-clojure :exclude [reset!])
  (:require [clojure.core.async :as async]
            [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; Defaults
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:failure-threshold 5
   :reset-timeout-ms  10000
   :half-open-calls   1
   :failure?          (constantly false)
   :on-state-change   nil})

;; ---------------------------------------------------------------------------
;; Internal: state transitions
;;
;; All transitions read old/new state atomically via swap-vals! so that
;; exactly one thread observes (and notifies) each transition.
;; :epoch increments on every transition to :open; the reset timer only
;; fires for the epoch it was armed with, so a manual reset! followed by
;; a re-open cannot be moved to :half-open by a stale timer.
;; ---------------------------------------------------------------------------

(defn- notify-change!
  "Invoke the state-change callback. No-op when on-state-change is nil."
  [config old-status new-status]
  (when-let [f (:on-state-change config)]
    (f old-status new-status)))

(defn- transition!
  "Transition the atom state to new-status.
   Fires the callback only when an actual transition occurs."
  [state config new-status]
  (let [[old new] (swap-vals! state assoc
                              :status new-status :failures 0 :successes 0)]
    (when (not= (:status old) (:status new))
      (notify-change! config (:status old) (:status new)))))

(defn- record-success!
  "Record a success. In closed, resets the consecutive-failure count.
   In half-open, transitions to closed once successes reach half-open-calls."
  [state config]
  (let [[old new] (swap-vals! state
                              (fn [{:keys [status successes] :as s}]
                                (case status
                                  :closed
                                  (assoc s :failures 0)

                                  :half-open
                                  (let [new-successes (inc successes)]
                                    (if (>= new-successes (:half-open-calls config))
                                      (assoc s :status :closed :failures 0 :successes 0)
                                      (assoc s :successes new-successes)))

                                  ;; :open — no-op
                                  s)))]
    (when (and (= :half-open (:status old))
               (= :closed (:status new)))
      (notify-change! config :half-open :closed))))

(defn- record-failure!
  "Record a failure. In closed, transitions to open when consecutive
   failures reach failure-threshold. In half-open, transitions to open
   immediately."
  [state config reset-ch]
  (let [[old new] (swap-vals! state
                              (fn [{:keys [status failures] :as s}]
                                (case status
                                  :closed
                                  (let [new-failures (inc failures)]
                                    (if (>= new-failures (:failure-threshold config))
                                      (-> s
                                          (assoc :status :open :failures new-failures)
                                          (update :epoch inc))
                                      (assoc s :failures new-failures)))

                                  :half-open
                                  (-> s
                                      (assoc :status :open :failures 0 :successes 0)
                                      (update :epoch inc))

                                  ;; :open — no-op
                                  s)))]
    (when (and (not= :open (:status old))
               (= :open (:status new)))
      (notify-change! config (:status old) :open)
      (async/put! reset-ch (:epoch new)))))

;; ---------------------------------------------------------------------------
;; Internal: reset timer go-loop
;; ---------------------------------------------------------------------------

(defn- start-reset-loop!
  "Go-loop that listens on reset-ch and transitions to half-open
   after reset-timeout-ms. Each message carries the epoch of the open
   transition that armed it; a stale epoch (breaker was reset and
   re-opened meanwhile) is ignored."
  [state config reset-ch closed?]
  (async/go-loop []
    (when-not @closed?
      (when-let [epoch (async/<! reset-ch)]
        (async/<! (async/timeout (:reset-timeout-ms config)))
        (when-not @closed?
          (let [[old new] (swap-vals! state
                                      (fn [s]
                                        (if (and (= :open (:status s))
                                                 (= epoch (:epoch s)))
                                          (assoc s :status :half-open :successes 0)
                                          s)))]
            (when (and (= :open (:status old))
                       (= :half-open (:status new)))
              (notify-change! config :open :half-open))))
        (recur)))))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn create
  "Create a Circuit Breaker instance.
   opts:
     :failure-threshold — consecutive failure count threshold (default: 5)
     :reset-timeout-ms  — wait time in ms before open -> half-open (default: 10000)
     :half-open-calls   — successes needed in half-open to close (default: 1)
     :failure?          — return-value-based failure predicate (default: (constantly false))
     :on-state-change   — (fn [old-status new-status]) state transition callback"
  [opts]
  (let [config   (merge defaults opts)
        state    (atom {:status :closed :failures 0 :successes 0 :epoch 0})
        reset-ch (async/chan (async/sliding-buffer 1))
        closed?  (atom false)]
    (start-reset-loop! state config reset-ch closed?)
    {:state    state
     :config   config
     :reset-ch reset-ch
     :closed?  closed?}))

(defn status
  "Return the current Circuit Breaker state: :closed | :open | :half-open"
  [breaker]
  (:status @(:state breaker)))

(defn reset!
  "Manually reset the Circuit Breaker to :closed."
  [breaker]
  (transition! (:state breaker) (:config breaker) :closed))

(defn shutdown!
  "Stop the go-loop and release resources. Idempotent."
  [breaker]
  (clojure.core/reset! (:closed? breaker) true)
  (async/close! (:reset-ch breaker)))

(defn wrap
  "Wrap function f with the Circuit Breaker.
   - :closed / :half-open: executes f, records success/failure
   - :open: skips f, returns {:resilience/rejected :circuit-open}
   Exceptions are re-thrown after being counted as failures.
   Note: half-open does not limit concurrent probe calls; half-open-calls
   only sets how many successes are needed to close."
  [breaker f]
  (fn [& args]
    (let [{:keys [state config reset-ch]} breaker
          current-status (:status @state)]
      (if (= current-status :open)
        (rejected/reject :circuit-open)
        (try
          (let [result (apply f args)]
            (if ((:failure? config) result)
              (do (record-failure! state config reset-ch)
                  result)
              (do (record-success! state config)
                  result)))
          (catch Exception e
            (record-failure! state config reset-ch)
            (throw e)))))))

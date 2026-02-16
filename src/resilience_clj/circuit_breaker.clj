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
  (let [prev-status (:status @state)]
    (swap! state assoc :status new-status :failures 0 :successes 0)
    (when (not= prev-status new-status)
      (notify-change! config prev-status new-status))))

(defn- record-success!
  "Record a success. In half-open, transitions to closed once
   successes reach half-open-calls."
  [state config]
  (let [old-state  @state
        new-state  (swap! state
                         (fn [{:keys [status successes] :as s}]
                           (if (= status :half-open)
                             (let [new-successes (inc successes)]
                               (if (>= new-successes (:half-open-calls config))
                                 (assoc s :status :closed :failures 0 :successes 0)
                                 (assoc s :successes new-successes)))
                             s)))]
    (when (and (= :half-open (:status old-state))
               (= :closed (:status new-state)))
      (notify-change! config :half-open :closed))))

(defn- record-failure!
  "Record a failure. In closed, transitions to open when failures reach
   failure-threshold. In half-open, transitions to open immediately."
  [state config reset-ch]
  (let [old-state  @state
        new-state  (swap! state
                         (fn [{:keys [status failures] :as s}]
                           (case status
                             :closed
                             (let [new-failures (inc failures)]
                               (if (>= new-failures (:failure-threshold config))
                                 (assoc s :status :open :failures new-failures)
                                 (assoc s :failures new-failures)))

                             :half-open
                             (assoc s :status :open :failures 0 :successes 0)

                             ;; :open — no-op
                             s)))]
    (when (and (not= :open (:status old-state))
               (= :open (:status new-state)))
      (notify-change! config (:status old-state) :open)
      (async/put! reset-ch :reset))))

;; ---------------------------------------------------------------------------
;; Internal: reset timer go-loop
;; ---------------------------------------------------------------------------

(defn- start-reset-loop!
  "Go-loop that listens on reset-ch and transitions to half-open
   after reset-timeout-ms."
  [state config reset-ch closed?]
  (async/go-loop []
    (when-not @closed?
      (when-let [_ (async/<! reset-ch)]
        (async/<! (async/timeout (:reset-timeout-ms config)))
        (when-not @closed?
          (let [old-state @state
                new-state (swap! state
                                 (fn [{:keys [status] :as s}]
                                   (if (= status :open)
                                     (assoc s :status :half-open :successes 0)
                                     s)))]
            (when (and (= :open (:status old-state))
                       (= :half-open (:status new-state)))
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
        state    (atom {:status :closed :failures 0 :successes 0})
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
   Exceptions are re-thrown after being counted as failures."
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

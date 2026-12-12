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
;; Each state generation rejects completions from earlier generations.
;; ---------------------------------------------------------------------------

(defn- notify-change! [config old-status new-status]
  (when-let [f (:on-state-change config)]
    (try (f old-status new-status)
         (catch Exception e
           (.log (java.util.logging.Logger/getLogger "resilience-clj.circuit-breaker")
                 java.util.logging.Level/WARNING "State change callback failed" e)))))

(defn- transition! [state config new-status]
  (let [[old new] (swap-vals! state #(-> %
                                        (assoc :status new-status :failures 0 :successes 0)
                                        (update :epoch inc)))]
    (when (not= (:status old) (:status new))
      (notify-change! config (:status old) (:status new)))))

(defn- record-success! [state config epoch]
  (let [[old new] (swap-vals! state
                              (fn [{:keys [status successes] :as s}]
                                (if (not= epoch (:epoch s))
                                  s
                                  (case status
                                    :closed (assoc s :failures 0)
                                    :half-open (let [n (inc successes)]
                                                 (if (>= n (:half-open-calls config))
                                                   (-> s
                                                       (assoc :status :closed :failures 0 :successes 0)
                                                       (update :epoch inc))
                                                   (assoc s :successes n)))
                                    s))))]
    (when (and (= :half-open (:status old)) (= :closed (:status new)))
      (notify-change! config :half-open :closed))))

(defn- half-open! [state config closed? epoch]
  (let [[old new] (swap-vals! state
                              (fn [s]
                                (if (and (not @closed?) (= :open (:status s)) (= epoch (:epoch s)))
                                  (-> s
                                      (assoc :status :half-open :successes 0)
                                      (update :epoch inc))
                                  s)))]
    (when (and (= :open (:status old)) (= :half-open (:status new)))
      (notify-change! config :open :half-open))))

(defn- reset-timeout [{:keys [status deadline]}]
  (when (= status :open)
    (async/timeout (max 0 (long (Math/ceil (/ (double (- deadline (System/nanoTime))) 1000000.0)))))))

(defn- start-reset-loop! [state config reset-ch closed?]
  (async/go-loop []
    (let [snapshot @state
          timeout (reset-timeout snapshot)
          [value port] (async/alts! (cond-> [reset-ch] timeout (conj timeout)) :priority true)]
      (when (and (not @closed?) (or (not= port reset-ch) value))
        (when (= port timeout)
          (half-open! state config closed? (:epoch snapshot)))
        (recur)))))

(defn- open-state [s config failures]
  (-> s
      (assoc :status :open :failures failures :successes 0
             :deadline (+ (System/nanoTime) (* 1000000 (:reset-timeout-ms config))))
      (update :epoch inc)))

(defn- record-failure! [state config reset-ch epoch]
  (let [[old new] (swap-vals! state
                              (fn [{:keys [status failures] :as s}]
                                (if (not= epoch (:epoch s))
                                  s
                                  (case status
                                    :closed (let [n (inc failures)]
                                              (if (>= n (:failure-threshold config))
                                                (open-state s config n)
                                                (assoc s :failures n)))
                                    :half-open (open-state s config 0)
                                    s))))]
    (when (and (not= :open (:status old)) (= :open (:status new)))
      (async/put! reset-ch true)
      (notify-change! config (:status old) :open))))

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
     :on-state-change   — (fn [old-status new-status]) state transition callback;
                          exceptions are logged and ignored"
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
          {:keys [status epoch]} @state]
      (if (= status :open)
        (rejected/reject :circuit-open)
        (try
          (let [result (apply f args)]
            (if ((:failure? config) result)
              (do (record-failure! state config reset-ch epoch)
                  result)
              (do (record-success! state config epoch)
                  result)))
          (catch Exception e
            (record-failure! state config reset-ch epoch)
            (throw e)))))))

(ns resilience-clj.circuit-breaker
  (:refer-clojure :exclude [reset!])
  (:require [clojure.core.async :as async]
            [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; デフォルト設定
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:failure-threshold 5
   :reset-timeout-ms  10000
   :half-open-calls   1
   :failure?          (constantly false)
   :on-state-change   nil})

;; ---------------------------------------------------------------------------
;; 内部: 状態遷移
;; ---------------------------------------------------------------------------

(defn- notify-change!
  "状態変化コールバックを呼ぶ。on-state-change が nil なら何もしない。"
  [config old-status new-status]
  (when-let [f (:on-state-change config)]
    (f old-status new-status)))

(defn- transition!
  "atom 内の状態を new-status に遷移させる。
   実際に遷移が起きた場合のみコールバックを発火する。"
  [state config new-status]
  (let [prev-status (:status @state)]
    (swap! state assoc :status new-status :failures 0 :successes 0)
    (when (not= prev-status new-status)
      (notify-change! config prev-status new-status))))

(defn- record-success!
  "成功を記録する。half-open 時は成功数が half-open-calls に達したら closed に遷移。"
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
  "失敗を記録する。closed 時は failure-threshold に達したら open に遷移。
   half-open 時は即座に open に遷移。"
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

                             ;; :open — 何もしない
                             s)))]
    (when (and (not= :open (:status old-state))
               (= :open (:status new-state)))
      (notify-change! config (:status old-state) :open)
      (async/put! reset-ch :reset))))

;; ---------------------------------------------------------------------------
;; 内部: reset タイマー go-loop
;; ---------------------------------------------------------------------------

(defn- start-reset-loop!
  "reset-ch からメッセージを受け取り、reset-timeout-ms 後に half-open に遷移する go-loop。"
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
;; 公開 API
;; ---------------------------------------------------------------------------

(defn create
  "Circuit Breaker インスタンスを生成する。
   opts:
     :failure-threshold — 連続失敗数の閾値 (default: 5)
     :reset-timeout-ms  — open → half-open までの待機時間 ms (default: 10000)
     :half-open-calls   — half-open で closed に戻るために必要な成功数 (default: 1)
     :failure?          — 戻り値ベースの失敗判定関数 (default: (constantly false))
     :on-state-change   — (fn [old-status new-status]) 状態遷移コールバック"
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
  "現在の Circuit Breaker の状態を返す。 :closed | :open | :half-open"
  [breaker]
  (:status @(:state breaker)))

(defn reset!
  "Circuit Breaker を手動で :closed にリセットする。"
  [breaker]
  (transition! (:state breaker) (:config breaker) :closed))

(defn shutdown!
  "go-loop を停止し、リソースを解放する。冪等。"
  [breaker]
  (clojure.core/reset! (:closed? breaker) true)
  (async/close! (:reset-ch breaker)))

(defn wrap
  "関数 f を Circuit Breaker でラップする。
   - :closed / :half-open 時: f を実行し、成功/失敗を記録
   - :open 時: f を実行せず {:resilience/rejected :circuit-open} を返す
   例外は呼び出し元に再 throw する（失敗としてカウントした上で）。"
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

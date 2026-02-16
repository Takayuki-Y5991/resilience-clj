(ns resilience-clj.retry
  (:require [clojure.core.async :as async]))

;; ---------------------------------------------------------------------------
;; デフォルト設定
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:max-attempts   3
   :backoff-ms     1000
   :backoff-factor 2
   :jitter         0.1
   :retry?         (constantly false)})

;; ---------------------------------------------------------------------------
;; 内部: バックオフ計算
;; ---------------------------------------------------------------------------

(defn- calc-backoff-ms
  "attempt 回目（0-indexed）のバックオフ時間を計算する。
   base * factor^attempt に jitter を加える。"
  [{:keys [backoff-ms backoff-factor jitter]} attempt]
  (let [base-delay (* backoff-ms (Math/pow backoff-factor attempt))
        jitter-range (* base-delay jitter)
        jitter-val (if (pos? jitter-range)
                     (* jitter-range (- (* 2 (Math/random)) 1))
                     0.0)]
    (max 0 (long (+ base-delay jitter-val)))))

;; ---------------------------------------------------------------------------
;; 公開 API
;; ---------------------------------------------------------------------------

(defn wrap
  "関数 f を同期リトライでラップする。
   opts:
     :max-attempts   — 最大試行回数 (default: 3)
     :backoff-ms     — 初回バックオフ ms (default: 1000)
     :backoff-factor — 指数バックオフの倍率 (default: 2)
     :jitter         — ジッター係数 0.0〜1.0 (default: 0.1)
     :retry?         — 戻り値ベースのリトライ判定関数 (default: (constantly false))"
  [f opts]
  (let [config (merge defaults opts)]
    (fn [& args]
      (loop [attempt 0
             last-exception nil
             last-result    nil]
        (if (>= attempt (:max-attempts config))
          ;; リトライ回数を使い切った
          (if last-exception
            (throw last-exception)
            last-result)
          ;; 試行
          (let [[result exception]
                (try
                  [(apply f args) nil]
                  (catch Exception e
                    [nil e]))]
            (cond
              ;; 例外発生
              exception
              (if (< (inc attempt) (:max-attempts config))
                (do (Thread/sleep (calc-backoff-ms config attempt))
                    (recur (inc attempt) exception nil))
                (throw exception))

              ;; 戻り値ベースのリトライ判定
              ((:retry? config) result)
              (if (< (inc attempt) (:max-attempts config))
                (do (Thread/sleep (calc-backoff-ms config attempt))
                    (recur (inc attempt) nil result))
                result)

              ;; 成功
              :else
              result)))))))

(defn wrap-async
  "関数 f を非同期リトライでラップする。戻り値は core.async channel。
   go-block 内で async/timeout を使うため、go-block 内でも安全に使える。
   opts は wrap と同じ。"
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

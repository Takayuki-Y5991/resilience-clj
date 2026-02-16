# resilience-clj

不安定な外部リソース（HTTP API、DB、メッセージキュー等）への呼び出しを安全にするための汎用レジリエンスライブラリ。

Plain data、高階関数パターン、`comp` / `->` による自然な合成。

## 依存関係

```clojure
;; project.clj
[org.clojars.konkon/resilience-clj "0.1.0"]
```

## Circuit Breaker

```clojure
(require '[resilience-clj.circuit-breaker :as cb])

;; 作成
(def breaker (cb/create {:failure-threshold 5
                         :reset-timeout-ms  10000
                         :half-open-calls   1
                         :failure?          (fn [result]
                                              (and (map? result)
                                                   (>= (:status result) 500)))
                         :on-state-change   (fn [old new]
                                              (println "Circuit:" old "->" new))}))

;; 関数をラップ
(def safe-call (cb/wrap breaker http-get))

;; 使用
(safe-call "https://api.example.com")
;; => 正常時: http-get の戻り値そのまま
;; => 遮断時: {:resilience/rejected :circuit-open}

;; 状態確認
(cb/status breaker)  ;; => :closed | :open | :half-open

;; 手動リセット
(cb/reset! breaker)

;; シャットダウン（go-loop 停止）
(cb/shutdown! breaker)
```

## Retry

```clojure
(require '[resilience-clj.retry :as retry])

;; 同期版
(def resilient-call
  (retry/wrap http-get {:max-attempts   3
                        :backoff-ms     1000
                        :backoff-factor 2
                        :jitter         0.1
                        :retry?         (fn [r] (>= (:status r) 500))}))

(resilient-call "https://api.example.com")

;; 非同期版（戻り値は core.async channel）
(require '[clojure.core.async :as async])

(def async-call
  (retry/wrap-async http-get {:max-attempts 3 :backoff-ms 500}))

(async/<!! (async-call "https://api.example.com"))
```

## Timeout

```clojure
(require '[resilience-clj.timeout :as timeout])

(def safe-call (timeout/wrap http-get {:timeout-ms 3000}))

(safe-call "https://api.example.com")
;; => 正常時: http-get の戻り値そのまま
;; => タイムアウト時: {:resilience/rejected :timeout}
```

## 拒否レスポンス

全モジュールが統一形式 `{:resilience/rejected <reason>}` で拒否を表現する。

```clojure
(require '[resilience-clj.rejected :as rejected])

(rejected/rejected? {:resilience/rejected :timeout})    ;; => true
(rejected/reason {:resilience/rejected :circuit-open})  ;; => :circuit-open
(rejected/reject :custom-reason)                        ;; => {:resilience/rejected :custom-reason}
```

## 組み合わせ

```clojure
;; Circuit Breaker + Retry
(def breaker (cb/create {:failure-threshold 5 :reset-timeout-ms 10000}))

(def resilient-call
  (-> http-get
      (retry/wrap {:max-attempts 3 :backoff-ms 500})
      (->> (cb/wrap breaker))))

(resilient-call "https://api.example.com")
;; retry が先に適用され、それでも失敗したら circuit breaker がカウント

;; Timeout + Retry + Circuit Breaker
(def resilient-call
  (-> http-get
      (timeout/wrap {:timeout-ms 3000})
      (retry/wrap {:max-attempts 3 :backoff-ms 500 :retry? rejected/rejected?})
      (->> (cb/wrap breaker))))
```

## 設計原則

- Plain data（defrecord 不使用）
- 関数 in → 関数 out（高階関数パターン）
- 各パターンは独立して使える
- 組み合わせは `comp` や `->` で自然にできる
- 状態は明示的に管理し、ライフサイクルを制御可能にする

## License

MIT

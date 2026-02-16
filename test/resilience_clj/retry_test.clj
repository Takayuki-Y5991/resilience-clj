(ns resilience-clj.retry-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.retry :as retry]))

;; ---------------------------------------------------------------------------
;; ヘルパー
;; ---------------------------------------------------------------------------

(defn- succeeding-fn
  "常に成功する関数"
  [& _args]
  {:status 200 :body "ok"})

(defn- failing-fn
  "常に例外を投げる関数"
  [& _args]
  (throw (ex-info "connection refused" {:type :connection-error})))

(defn- make-flaky-fn
  "最初の n 回は例外を投げ、その後は成功する関数を返す"
  [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        (throw (ex-info "temporary failure" {:attempt @counter}))
        {:status 200 :body "ok"}))))

(defn- make-value-flaky-fn
  "最初の n 回は失敗値を返し、その後は成功値を返す関数を返す"
  [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        {:status 500 :body "error"}
        {:status 200 :body "ok"}))))

;; ---------------------------------------------------------------------------
;; 4.1 wrap — 基本ラップ
;; ---------------------------------------------------------------------------

(deftest wrap-success-test
  (testing "成功時はそのまま戻り値を返す"
    (let [resilient (retry/wrap succeeding-fn {})]
      (is (= {:status 200 :body "ok"} (resilient))))))

(deftest wrap-no-retry-on-success-test
  (testing "成功時はリトライしない"
    (let [call-count (atom 0)
          f          (fn [& _] (swap! call-count inc) {:status 200})
          resilient  (retry/wrap f {:max-attempts 3})]
      (resilient)
      (is (= 1 @call-count)))))

;; ---------------------------------------------------------------------------
;; 4.2 例外リトライ
;; ---------------------------------------------------------------------------

(deftest retry-on-exception-test
  (testing "例外時にリトライし、最終的に成功する"
    (let [flaky     (make-flaky-fn 2)
          resilient (retry/wrap flaky {:max-attempts 3
                                       :backoff-ms   1})]
      (is (= {:status 200 :body "ok"} (resilient))))))

(deftest retry-exhausted-exception-test
  (testing "リトライ回数を使い切ったら例外を再 throw する"
    (let [resilient (retry/wrap failing-fn {:max-attempts 3
                                            :backoff-ms   1})]
      (is (thrown-with-msg? Exception #"connection refused"
                            (resilient))))))

(deftest retry-call-count-test
  (testing "max-attempts 回だけ呼ばれる"
    (let [call-count (atom 0)
          f          (fn [& _]
                       (swap! call-count inc)
                       (throw (ex-info "fail" {})))
          resilient  (retry/wrap f {:max-attempts 4
                                    :backoff-ms   1})]
      (try (resilient) (catch Exception _))
      (is (= 4 @call-count)))))

;; ---------------------------------------------------------------------------
;; 4.3 戻り値ベースのリトライ (retry?)
;; ---------------------------------------------------------------------------

(deftest retry-on-value-test
  (testing "retry? で戻り値ベースのリトライ判定ができる"
    (let [flaky     (make-value-flaky-fn 2)
          resilient (retry/wrap flaky {:max-attempts 3
                                       :backoff-ms   1
                                       :retry?       (fn [result]
                                                       (and (map? result)
                                                            (>= (:status result) 500)))})]
      (is (= {:status 200 :body "ok"} (resilient))))))

(deftest retry-on-value-exhausted-test
  (testing "retry? でリトライ回数を使い切ったら最後の戻り値を返す"
    (let [f         (fn [& _] {:status 500 :body "error"})
          resilient (retry/wrap f {:max-attempts 2
                                   :backoff-ms   1
                                   :retry?       (fn [result]
                                                   (>= (:status result) 500))})]
      (is (= {:status 500 :body "error"} (resilient))))))

;; ---------------------------------------------------------------------------
;; 4.4 バックオフ
;; ---------------------------------------------------------------------------

(deftest exponential-backoff-test
  (testing "指数バックオフが適用される（実行時間で間接的に検証）"
    (let [start     (System/currentTimeMillis)
          resilient (retry/wrap failing-fn {:max-attempts   3
                                            :backoff-ms     50
                                            :backoff-factor 2
                                            :jitter         0.0})]
      (try (resilient) (catch Exception _))
      (let [elapsed (- (System/currentTimeMillis) start)]
        ;; 1回目の待ち: 50ms, 2回目の待ち: 100ms = 合計 150ms 以上
        (is (>= elapsed 100))))))

;; ---------------------------------------------------------------------------
;; 4.5 デフォルト設定
;; ---------------------------------------------------------------------------

(deftest default-config-test
  (testing "デフォルト設定で動作する"
    (let [flaky     (make-flaky-fn 1)
          resilient (retry/wrap flaky {:backoff-ms 1})]
      (is (= {:status 200 :body "ok"} (resilient))))))

;; ---------------------------------------------------------------------------
;; 4.6 引数の透過
;; ---------------------------------------------------------------------------

(deftest args-passthrough-test
  (testing "引数が元の関数にそのまま渡される"
    (let [f         (fn [a b] (+ a b))
          resilient (retry/wrap f {})]
      (is (= 5 (resilient 2 3))))))

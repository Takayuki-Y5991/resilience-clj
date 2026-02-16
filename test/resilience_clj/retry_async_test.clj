(ns resilience-clj.retry-async-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [clojure.core.async :as async]
   [resilience-clj.retry :as retry]))

;; ---------------------------------------------------------------------------
;; ヘルパー
;; ---------------------------------------------------------------------------

(defn- succeeding-fn [& _args]
  {:status 200 :body "ok"})

(defn- failing-fn [& _args]
  (throw (ex-info "connection refused" {:type :connection-error})))

(defn- make-flaky-fn [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        (throw (ex-info "temporary failure" {:attempt @counter}))
        {:status 200 :body "ok"}))))

(defn- make-value-flaky-fn [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        {:status 500 :body "error"}
        {:status 200 :body "ok"}))))

;; ---------------------------------------------------------------------------
;; 5.1 wrap-async — 基本
;; ---------------------------------------------------------------------------

(deftest wrap-async-success-test
  (testing "成功時は channel から戻り値を取得できる"
    (let [resilient (retry/wrap-async succeeding-fn {})
          result    (async/<!! (resilient))]
      (is (= {:status 200 :body "ok"} result)))))

(deftest wrap-async-no-retry-on-success-test
  (testing "成功時はリトライしない"
    (let [call-count (atom 0)
          f          (fn [& _] (swap! call-count inc) {:status 200})
          resilient  (retry/wrap-async f {:max-attempts 3})
          _          (async/<!! (resilient))]
      (is (= 1 @call-count)))))

;; ---------------------------------------------------------------------------
;; 5.2 例外リトライ（非同期）
;; ---------------------------------------------------------------------------

(deftest wrap-async-retry-on-exception-test
  (testing "例外時にリトライし、最終的に成功する"
    (let [flaky     (make-flaky-fn 2)
          resilient (retry/wrap-async flaky {:max-attempts 3
                                             :backoff-ms   1})
          result    (async/<!! (resilient))]
      (is (= {:status 200 :body "ok"} result)))))

(deftest wrap-async-retry-exhausted-test
  (testing "リトライ回数を使い切ったら例外を channel に返す"
    (let [resilient (retry/wrap-async failing-fn {:max-attempts 3
                                                   :backoff-ms   1})
          result    (async/<!! (resilient))]
      (is (instance? Throwable result)))))

;; ---------------------------------------------------------------------------
;; 5.3 戻り値ベースのリトライ（非同期）
;; ---------------------------------------------------------------------------

(deftest wrap-async-retry-on-value-test
  (testing "retry? で戻り値ベースのリトライ判定ができる"
    (let [flaky     (make-value-flaky-fn 2)
          resilient (retry/wrap-async flaky {:max-attempts 3
                                             :backoff-ms   1
                                             :retry?       (fn [r] (>= (:status r) 500))})
          result    (async/<!! (resilient))]
      (is (= {:status 200 :body "ok"} result)))))

;; ---------------------------------------------------------------------------
;; 5.4 引数の透過（非同期）
;; ---------------------------------------------------------------------------

(deftest wrap-async-args-passthrough-test
  (testing "引数が元の関数にそのまま渡される"
    (let [f         (fn [a b] (+ a b))
          resilient (retry/wrap-async f {})
          result    (async/<!! (resilient 2 3))]
      (is (= 5 result)))))


;; ---------------------------------------------------------------------------
;; 5.5 戻り値ベースのリトライ回数使い切り（非同期）
;; ---------------------------------------------------------------------------

(deftest wrap-async-retry-on-value-exhausted-test
  (testing "retry? でリトライ回数を使い切ったら最後の戻り値を返す"
    (let [f         (fn [& _] {:status 500 :body "error"})
          resilient (retry/wrap-async f {:max-attempts 2
                                          :backoff-ms   1
                                          :retry?       (fn [r] (>= (:status r) 500))})
          result    (async/<!! (resilient))]
      (is (= {:status 500 :body "error"} result)))))

;; ---------------------------------------------------------------------------
;; 5.6 指数バックオフ（非同期）
;; ---------------------------------------------------------------------------

(deftest wrap-async-backoff-test
  (testing "非同期版でも指数バックオフが適用される"
    (let [start     (System/currentTimeMillis)
          resilient (retry/wrap-async failing-fn {:max-attempts   3
                                                   :backoff-ms     50
                                                   :backoff-factor 2
                                                   :jitter         0.0})
          _         (async/<!! (resilient))
          elapsed   (- (System/currentTimeMillis) start)]
      (is (>= elapsed 100)))))

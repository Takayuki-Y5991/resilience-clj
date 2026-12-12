(ns resilience-clj.retry-async-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [clojure.core.async :as async]
   [resilience-clj.retry :as retry]))

;; ---------------------------------------------------------------------------
;; Helpers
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
;; 5.1 wrap-async — basics
;; ---------------------------------------------------------------------------

(deftest wrap-async-success-test
  (testing "retrieves the result from the channel on success"
    (let [resilient (retry/wrap-async succeeding-fn {})
          result    (async/<!! (resilient))]
      (is (= {:status 200 :body "ok"} result)))))

(deftest wrap-async-no-retry-on-success-test
  (testing "does not retry on success"
    (let [call-count (atom 0)
          f          (fn [& _] (swap! call-count inc) {:status 200})
          resilient  (retry/wrap-async f {:max-attempts 3})
          _          (async/<!! (resilient))]
      (is (= 1 @call-count)))))

;; ---------------------------------------------------------------------------
;; 5.2 exception retry (async)
;; ---------------------------------------------------------------------------

(deftest wrap-async-retry-on-exception-test
  (testing "retries on exception and eventually succeeds"
    (let [flaky     (make-flaky-fn 2)
          resilient (retry/wrap-async flaky {:max-attempts 3
                                             :backoff-ms   1})
          result    (async/<!! (resilient))]
      (is (= {:status 200 :body "ok"} result)))))

(deftest wrap-async-retry-exhausted-test
  (testing "returns the exception on the channel when retries are exhausted"
    (let [resilient (retry/wrap-async failing-fn {:max-attempts 3
                                                   :backoff-ms   1})
          result    (async/<!! (resilient))]
      (is (instance? Throwable result)))))

(deftest wrap-async-interruption-stops-retry-test
  (let [calls (atom 0)
        error (InterruptedException. "interrupted")
        resilient (retry/wrap-async (fn [] (swap! calls inc) (throw error))
                                    {:backoff-ms 0})]
    (is (identical? error (async/<!! (resilient))))
    (is (= 1 @calls))))

;; ---------------------------------------------------------------------------
;; 5.3 return-value-based retry (async)
;; ---------------------------------------------------------------------------

(deftest wrap-async-retry-on-value-test
  (testing "retry? enables return-value-based retry"
    (let [flaky     (make-value-flaky-fn 2)
          resilient (retry/wrap-async flaky {:max-attempts 3
                                             :backoff-ms   1
                                             :retry?       (fn [r] (>= (:status r) 500))})
          result    (async/<!! (resilient))]
      (is (= {:status 200 :body "ok"} result)))))

;; ---------------------------------------------------------------------------
;; 5.4 argument passthrough (async)
;; ---------------------------------------------------------------------------

(deftest wrap-async-args-passthrough-test
  (testing "arguments are passed through to the original function"
    (let [f         (fn [a b] (+ a b))
          resilient (retry/wrap-async f {})
          result    (async/<!! (resilient 2 3))]
      (is (= 5 result)))))

;; ---------------------------------------------------------------------------
;; 5.5 return-value retry exhaustion (async)
;; ---------------------------------------------------------------------------

(deftest wrap-async-retry-on-value-exhausted-test
  (testing "returns last result when retries are exhausted via retry?"
    (let [f         (fn [& _] {:status 500 :body "error"})
          resilient (retry/wrap-async f {:max-attempts 2
                                          :backoff-ms   1
                                          :retry?       (fn [r] (>= (:status r) 500))})
          result    (async/<!! (resilient))]
      (is (= {:status 500 :body "error"} result)))))

;; ---------------------------------------------------------------------------
;; 5.6 exponential backoff (async)
;; ---------------------------------------------------------------------------

(deftest wrap-async-backoff-test
  (testing "exponential backoff is applied in async version"
    (let [start     (System/currentTimeMillis)
          resilient (retry/wrap-async failing-fn {:max-attempts   3
                                                   :backoff-ms     50
                                                   :backoff-factor 2
                                                   :jitter         0.0})
          _         (async/<!! (resilient))
          elapsed   (- (System/currentTimeMillis) start)]
      (is (>= elapsed 100)))))

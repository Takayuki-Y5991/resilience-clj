(ns resilience-clj.retry-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.retry :as retry]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- succeeding-fn
  "Always succeeds."
  [& _args]
  {:status 200 :body "ok"})

(defn- failing-fn
  "Always throws an exception."
  [& _args]
  (throw (ex-info "connection refused" {:type :connection-error})))

(defn- make-flaky-fn
  "Returns a fn that throws for the first n calls, then succeeds."
  [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        (throw (ex-info "temporary failure" {:attempt @counter}))
        {:status 200 :body "ok"}))))

(defn- make-value-flaky-fn
  "Returns a fn that returns a failure value for the first n calls, then succeeds."
  [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        {:status 500 :body "error"}
        {:status 200 :body "ok"}))))

;; ---------------------------------------------------------------------------
;; 4.1 wrap — basics
;; ---------------------------------------------------------------------------

(deftest wrap-success-test
  (testing "returns the result as-is on success"
    (let [resilient (retry/wrap succeeding-fn {})]
      (is (= {:status 200 :body "ok"} (resilient))))))

(deftest wrap-no-retry-on-success-test
  (testing "does not retry on success"
    (let [call-count (atom 0)
          f          (fn [& _] (swap! call-count inc) {:status 200})
          resilient  (retry/wrap f {:max-attempts 3})]
      (resilient)
      (is (= 1 @call-count)))))

;; ---------------------------------------------------------------------------
;; 4.2 exception retry
;; ---------------------------------------------------------------------------

(deftest retry-on-exception-test
  (testing "retries on exception and eventually succeeds"
    (let [flaky     (make-flaky-fn 2)
          resilient (retry/wrap flaky {:max-attempts 3
                                       :backoff-ms   1})]
      (is (= {:status 200 :body "ok"} (resilient))))))

(deftest retry-exhausted-exception-test
  (testing "re-throws exception when retries are exhausted"
    (let [resilient (retry/wrap failing-fn {:max-attempts 3
                                            :backoff-ms   1})]
      (is (thrown-with-msg? Exception #"connection refused"
                            (resilient))))))

(deftest retry-call-count-test
  (testing "calls f exactly max-attempts times"
    (let [call-count (atom 0)
          f          (fn [& _]
                       (swap! call-count inc)
                       (throw (ex-info "fail" {})))
          resilient  (retry/wrap f {:max-attempts 4
                                    :backoff-ms   1})]
      (try (resilient) (catch Exception _))
      (is (= 4 @call-count)))))

;; ---------------------------------------------------------------------------
;; 4.3 return-value-based retry (retry?)
;; ---------------------------------------------------------------------------

(deftest retry-on-value-test
  (testing "retry? enables return-value-based retry"
    (let [flaky     (make-value-flaky-fn 2)
          resilient (retry/wrap flaky {:max-attempts 3
                                       :backoff-ms   1
                                       :retry?       (fn [result]
                                                       (and (map? result)
                                                            (>= (:status result) 500)))})]
      (is (= {:status 200 :body "ok"} (resilient))))))

(deftest retry-on-value-exhausted-test
  (testing "returns last result when retries are exhausted via retry?"
    (let [f         (fn [& _] {:status 500 :body "error"})
          resilient (retry/wrap f {:max-attempts 2
                                   :backoff-ms   1
                                   :retry?       (fn [result]
                                                   (>= (:status result) 500))})]
      (is (= {:status 500 :body "error"} (resilient))))))

;; ---------------------------------------------------------------------------
;; 4.4 backoff
;; ---------------------------------------------------------------------------

(deftest exponential-backoff-test
  (testing "exponential backoff is applied (verified via elapsed time)"
    (let [start     (System/currentTimeMillis)
          resilient (retry/wrap failing-fn {:max-attempts   3
                                            :backoff-ms     50
                                            :backoff-factor 2
                                            :jitter         0.0})]
      (try (resilient) (catch Exception _))
      (let [elapsed (- (System/currentTimeMillis) start)]
        (is (>= elapsed 100))))))

;; ---------------------------------------------------------------------------
;; 4.5 default config
;; ---------------------------------------------------------------------------

(deftest default-config-test
  (testing "works with default config"
    (let [flaky     (make-flaky-fn 1)
          resilient (retry/wrap flaky {:backoff-ms 1})]
      (is (= {:status 200 :body "ok"} (resilient))))))

;; ---------------------------------------------------------------------------
;; 4.6 config validation
;; ---------------------------------------------------------------------------

(deftest invalid-max-attempts-test
  (doseq [wrapper [retry/wrap retry/wrap-async]
          value [0 -1 1.5 nil "3"]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (wrapper succeeding-fn {:max-attempts value})))))

(deftest interruption-stops-retry-test
  (let [calls (atom 0)
        error (InterruptedException. "interrupted")
        resilient (retry/wrap (fn [] (swap! calls inc) (throw error)) {:backoff-ms 0})]
    (is (identical? error (try (resilient) (catch InterruptedException e e))))
    (is (= 1 @calls))))

;; ---------------------------------------------------------------------------
;; 4.7 argument passthrough
;; ---------------------------------------------------------------------------

(deftest args-passthrough-test
  (testing "arguments are passed through to the original function"
    (let [f         (fn [a b] (+ a b))
          resilient (retry/wrap f {})]
      (is (= 5 (resilient 2 3))))))

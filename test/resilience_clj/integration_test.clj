(ns resilience-clj.integration-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.circuit-breaker :as cb]
   [resilience-clj.retry :as retry]
   [resilience-clj.timeout :as timeout]
   [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- make-flaky-fn
  "Returns a fn that throws for the first n calls, then succeeds."
  [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        (throw (ex-info "temporary failure" {:attempt @counter}))
        {:status 200 :body "ok"}))))

;; ---------------------------------------------------------------------------
;; 6.1 CB + Retry: recovery via retry
;; ---------------------------------------------------------------------------

(deftest cb-retry-recovery-test
  (testing "retry recovers before CB counts a failure"
    (let [breaker   (cb/create {:failure-threshold 2})
          flaky     (make-flaky-fn 2)
          resilient (-> flaky
                        (retry/wrap {:max-attempts 3 :backoff-ms 1})
                        (->> (cb/wrap breaker)))]
      (is (= {:status 200 :body "ok"} (resilient)))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.2 CB + Retry: retry exhausted, CB opens
;; ---------------------------------------------------------------------------

(deftest cb-retry-open-test
  (testing "CB opens when retry cannot recover"
    (let [breaker     (cb/create {:failure-threshold 2})
          always-fail (fn [& _] (throw (ex-info "fail" {})))
          resilient   (-> always-fail
                          (retry/wrap {:max-attempts 2 :backoff-ms 1})
                          (->> (cb/wrap breaker)))]
      (is (thrown? Exception (resilient)))
      (is (= :closed (cb/status breaker)))
      (is (thrown? Exception (resilient)))
      (is (= :open (cb/status breaker)))
      (is (= {:resilience/rejected :circuit-open} (resilient)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.3 CB open skips retry entirely
;; ---------------------------------------------------------------------------

(deftest cb-open-no-retry-test
  (testing "when CB is open, retry is not executed (f is never called)"
    (let [breaker    (cb/create {:failure-threshold 1})
          call-count (atom 0)
          f          (fn [& _]
                       (swap! call-count inc)
                       (throw (ex-info "fail" {})))
          resilient  (-> f
                         (retry/wrap {:max-attempts 3 :backoff-ms 1})
                         (->> (cb/wrap breaker)))]
      (is (thrown? Exception (resilient)))
      (is (= :open (cb/status breaker)))
      (let [before @call-count]
        (is (= {:resilience/rejected :circuit-open} (resilient)))
        (is (= before @call-count)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.4 composition order
;; ---------------------------------------------------------------------------

(deftest composition-order-test
  (testing "cb/wrap on the outside monitors the overall success/failure including retry"
    (let [breaker   (cb/create {:failure-threshold 3})
          make-fn   (fn [] (make-flaky-fn 2))
          resilient (fn []
                      (let [f (make-fn)]
                        (-> f
                            (retry/wrap {:max-attempts 3 :backoff-ms 1})
                            (->> (cb/wrap breaker)))))]
      (is (= {:status 200 :body "ok"} ((resilient))))
      (is (= {:status 200 :body "ok"} ((resilient))))
      (is (= {:status 200 :body "ok"} ((resilient))))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.5 CB + Retry + Timeout composition
;; ---------------------------------------------------------------------------

(deftest timeout-cancels-inner-retry-test
  (let [calls (atom 0)
        started (promise)
        finished (promise)
        blocked (promise)
        retried (retry/wrap (fn [] (swap! calls inc) (deliver started true) @blocked)
                            {:max-attempts 3 :backoff-ms 0})
        safe (timeout/wrap (fn [] (try (retried) (finally (deliver finished true))))
                           {:timeout-ms 1000})
        result (future (safe))]
    (try
      (is (= true (deref started 5000 ::not-started)))
      (is (= {:resilience/rejected :timeout} (deref result 5000 ::not-finished)))
      (is (= true (deref finished 5000 ::not-finished)))
      (is (= 1 @calls))
      (finally (deliver blocked nil)))))

(deftest cb-retry-timeout-composition-test
  (testing "Timeout + Retry + CB composition chain works correctly"
    (let [breaker   (cb/create {:failure-threshold 2})
          slow-fn   (fn [& _] (Thread/sleep 5000) {:status 200})
          resilient (-> slow-fn
                        (timeout/wrap {:timeout-ms 50})
                        (retry/wrap {:max-attempts 2
                                     :backoff-ms   1
                                     :retry?       rejected/rejected?})
                        (->> (cb/wrap breaker)))]
      (let [result (resilient)]
        (is (rejected/rejected? result))
        (is (= :timeout (rejected/reason result))))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest cb-retry-timeout-with-failure-detection-test
  (testing "CB opens when failure? treats rejection as failure"
    (let [breaker   (cb/create {:failure-threshold 1
                                :failure?          rejected/rejected?})
          slow-fn   (fn [& _] (Thread/sleep 5000) {:status 200})
          resilient (-> slow-fn
                        (timeout/wrap {:timeout-ms 50})
                        (->> (cb/wrap breaker)))]
      (let [result (resilient)]
        (is (= :timeout (rejected/reason result))))
      (is (= :open (cb/status breaker)))
      (is (= :circuit-open (rejected/reason (resilient))))
      (cb/shutdown! breaker))))
